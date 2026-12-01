package com.example.shanji.dev.ui.map.terrain;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.Tile;
import com.amap.api.maps.model.TileProvider;
import java.io.ByteArrayOutputStream;
import org.json.JSONObject;
import org.json.JSONArray;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.concurrent.CancellationException;

/** Research-only bounded raster overlay. All coordinate conversion uses the SDK GPS adapter. */
public class LocalTerrainTileProvider implements TileProvider {
    public interface Projector { LatLng convert(double longitude, double latitude); }
    public interface PayloadReader { byte[] read(String name,int limit) throws Exception; }
    // Keep the device-verified 256px SDK contract; supersample before encoding.
    private static final int LOGICAL_SIZE = 256;
    private static final int SIZE = 256;
    private static final int RENDER_SIZE = 512;
    // Preserve neighboring pixels while filtering, then crop the exact 256px footprint.
    private static final int TILE_PADDING = 2;
    private static final int MAX_ZOOM = 16;
    private final Bitmap image;
    private Bitmap overviewImage, middleImage;
    private final double[] mesh;
    private final int grid;
    private final double minX, minY, maxX, maxY;
    private final double[] boundary;
    private volatile boolean failed, closed;
    private volatile Runnable failureListener;
    private final List<ContourTileGeometry.Line> contours = new ArrayList<>();
    private final List<List<ContourTileGeometry.Label>> labels = new ArrayList<>();
    public final String attribution;
    public final double maxMeshErrorPixels;

    public final TerrainPackageDescriptor descriptor;
    public LocalTerrainTileProvider(Context context, String assetDirectory, Projector converter) throws Exception {
        this(context,TerrainPackageCatalog.readDescriptor(context,assetDirectory,null),converter);
    }
    public LocalTerrainTileProvider(Context context, TerrainPackageDescriptor metadata, Projector converter) throws Exception {
        this(context,metadata,converter,() -> false);
    }
    public LocalTerrainTileProvider(Context context, TerrainPackageDescriptor metadata, Projector converter,
            BooleanSupplier cancelled) throws Exception {
        this(metadata,converter,cancelled,(name,limit) -> TerrainPackageCatalog.readAsset(context,metadata.directory + "/" + name,limit));
    }
    public LocalTerrainTileProvider(TerrainPackageDescriptor metadata,Projector converter,
            BooleanSupplier cancelled,PayloadReader reader) throws Exception {
        descriptor = metadata;
        checkCancelled(cancelled);
        byte[] bitmapBytes = reader.read("hillshade.png",16 * 1024 * 1024);
        verifyHash(bitmapBytes,metadata.hillshadeSha256);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bitmapBytes,0,bitmapBytes.length,options);
        if (options.outWidth != metadata.width || options.outHeight != metadata.height)
            throw new IllegalArgumentException("Terrain bitmap header mismatch");
        attribution = metadata.attribution;
        double west = metadata.west, east = metadata.east, south = metadata.south, north = metadata.north;
        double[] prepared = null;
        double error = Double.POSITIVE_INFINITY;
        int cells = 8;
        while (cells <= 64) {
            checkCancelled(cancelled);
            prepared = new double[(cells + 1) * (cells + 1) * 2];
            for (int y = 0; y <= cells; y++) for (int x = 0; x <= cells; x++) {
                checkCancelled(cancelled);
                double[] point = project(converter, west + (east - west) * x / cells,
                    north - (north - south) * y / cells);
                int index = (y * (cells + 1) + x) * 2;
                prepared[index] = point[0]; prepared[index + 1] = point[1];
            }
            error = 0;
            // Check both triangle centroids against exact SDK conversion, not a uniform offset.
            for (int y = 0; y < cells; y++) for (int x = 0; x < cells; x++) {
                checkCancelled(cancelled);
                int a = (y * (cells + 1) + x) * 2, b = a + 2, c = a + (cells + 1) * 2, d = c + 2;
                int[][] triangles = {{a, b, c}, {b, c, d}, {a, b, d}, {a, c, d}};
                double[][] fractions = {{1.0/3,1.0/3},{2.0/3,2.0/3},{2.0/3,1.0/3},{1.0/3,2.0/3}};
                for (int t = 0; t < triangles.length; t++) {
                    double[] exact = project(converter, west + (east - west) * (x + fractions[t][0]) / cells,
                        north - (north - south) * (y + fractions[t][1]) / cells);
                    int[] v = triangles[t];
                    double px = (prepared[v[0]] + prepared[v[1]] + prepared[v[2]]) / 3;
                    double py = (prepared[v[0] + 1] + prepared[v[1] + 1] + prepared[v[2] + 1]) / 3;
                    error = Math.max(error, Math.hypot(exact[0] - px, exact[1] - py) * LOGICAL_SIZE * (1 << MAX_ZOOM));
                }
            }
            if (error <= 0.35) break;
            cells *= 2;
        }
        if (cells > 64) throw new IllegalArgumentException("Coordinate mesh tolerance exceeded");
        grid = cells; mesh = prepared; maxMeshErrorPixels = error;
        boundary = new double[grid * 8];
        int cursor = 0;
        for (int edge = 0; edge < 4; edge++) for (int p = 0; p < grid; p++) {
            int x = edge == 0 ? p : edge == 1 ? grid : edge == 2 ? grid - p : 0;
            int y = edge == 0 ? 0 : edge == 1 ? p : edge == 2 ? grid : grid - p;
            int index = (y * (grid + 1) + x) * 2;
            boundary[cursor++] = mesh[index]; boundary[cursor++] = mesh[index + 1];
        }
        double left = 1, top = 1, right = 0, bottom = 0;
        for (int i = 0; i < mesh.length; i += 2) {
            left = Math.min(left, mesh[i]); right = Math.max(right, mesh[i]);
            top = Math.min(top, mesh[i + 1]); bottom = Math.max(bottom, mesh[i + 1]);
        }
        minX = left; maxX = right; minY = top; maxY = bottom;
        checkCancelled(cancelled);
        byte[] bytes = reader.read("contours-wgs84.geojson",16 * 1024 * 1024);
        verifyHash(bytes, metadata.contoursSha256);
        JSONObject collection = new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        if (!"FeatureCollection".equals(collection.getString("type"))) throw new IllegalArgumentException("Invalid contours");
        JSONArray features = collection.getJSONArray("features");
        if (features.length() != metadata.contourPaths) throw new IllegalArgumentException("Contour count mismatch");
        int totalPoints = 0;
        for (int f = 0; f < features.length(); f++) {
            checkCancelled(cancelled);
            JSONObject feature = features.getJSONObject(f), geometry = feature.getJSONObject("geometry");
            if (!"LineString".equals(geometry.getString("type"))) throw new IllegalArgumentException("Unsupported contour");
            int elevation = TerrainPackageDescriptor.integer(feature.getJSONObject("properties"),"elevationM");
            JSONArray points = geometry.getJSONArray("coordinates");
            totalPoints += points.length();
            if (totalPoints > 200000) throw new IllegalArgumentException("Terrain vertex budget exceeded");
            if (points.length() < 2 || elevation % 20 != 0) throw new IllegalArgumentException("Invalid contour line");
            double[] xy = new double[points.length() * 2];
            for (int p = 0; p < points.length(); p++) {
                if (p % 64 == 0) checkCancelled(cancelled);
                JSONArray coordinate = points.getJSONArray(p);
                if (coordinate.length() != 2 || !(coordinate.get(0) instanceof Number) || !(coordinate.get(1) instanceof Number))
                    throw new IllegalArgumentException("Invalid contour coordinate");
                double lon = coordinate.getDouble(0), lat = coordinate.getDouble(1);
                if (!(lon >= west && lon <= east && lat >= south && lat <= north))
                    throw new IllegalArgumentException("Contour outside crop");
                double[] projected = project(converter, lon, lat);
                xy[p * 2] = projected[0]; xy[p * 2 + 1] = projected[1];
            }
            contours.add(new ContourTileGeometry.Line(elevation, xy));
        }
        for (int z = 11; z <= MAX_ZOOM; z++) {
            checkCancelled(cancelled);
            labels.add(ContourTileGeometry.labels(contours, z));
        }
        checkCancelled(cancelled);
        Bitmap decoded = BitmapFactory.decodeByteArray(bitmapBytes,0,bitmapBytes.length);
        if (decoded == null) throw new IllegalArgumentException("Terrain bitmap decode failed");
        if (decoded.getWidth() != metadata.width || decoded.getHeight() != metadata.height) {
            decoded.recycle(); throw new IllegalArgumentException("Terrain bitmap size mismatch");
        }
        try { checkCancelled(cancelled); }
        catch (CancellationException stopped) { decoded.recycle(); throw stopped; }
        image = decoded;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException("Terrain preparation cancelled");
    }

    private static void verifyHash(byte[] bytes,String expected) throws Exception {
        if (!TerrainPackageDescriptor.sha256(bytes).equals(expected)) throw new IllegalArgumentException("Terrain asset hash mismatch");
    }

    private static double[] project(Projector converter, double longitude, double latitude) {
        LatLng displayed = converter.convert(longitude, latitude);
        if (displayed == null || !Double.isFinite(displayed.latitude) || !Double.isFinite(displayed.longitude))
            throw new IllegalArgumentException("SDK coordinate conversion failed");
        return displayPoint(displayed);
    }

    private static double[] displayPoint(LatLng displayed) {
        double angle = Math.toRadians(displayed.latitude);
        return new double[]{(displayed.longitude + 180) / 360,
            (1 - Math.log(Math.tan(Math.PI / 4 + angle / 2)) / Math.PI) / 2};
    }

    public TerrainCoverage.State coverage(LatLng[] corners, float zoom) {
        double[] viewport = new double[corners.length * 2];
        for (int p = 0; p < corners.length; p++) {
            double[] point = displayPoint(corners[p]);
            // Unwrap around the first viewport corner; the Pacific is not a globe-spanning polygon.
            double x = point[0];
            if (p > 0) { if (x - viewport[0] > .5) x -= 1; else if (x - viewport[0] < -.5) x += 1; }
            viewport[p * 2] = x; viewport[p * 2 + 1] = point[1];
        }
        return TerrainCoverage.classify(boundary, viewport, zoom);
    }
    /** Display mesh boundary already converted by the caller's sole SDK coordinate adapter. */
    public LatLng[] displayBoundary() {
        LatLng[] result = new LatLng[boundary.length / 2];
        for (int i = 0; i < result.length; i++) {
            double longitude = boundary[i * 2] * 360 - 180;
            double latitude = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * boundary[i * 2 + 1]))));
            result[i] = new LatLng(latitude, longitude);
        }
        return result;
    }
    public boolean hasFailed() { return failed; }
    public void setFailureListener(Runnable listener) { failureListener = listener; }
    public synchronized void close() {
        closed = true; failureListener = null;
        if (!image.isRecycled()) image.recycle();
        if (overviewImage != null && overviewImage != image) overviewImage.recycle();
        if (middleImage != null && middleImage != image) middleImage.recycle();
        overviewImage = null; middleImage = null;
        contours.clear(); labels.clear();
    }

    private Bitmap shadingImage(int zoom) {
        if (zoom >= 15) return image;
        if (zoom <= 13) {
            if (overviewImage == null) overviewImage = smoothShading(16);
            return overviewImage;
        }
        if (middleImage == null) middleImage = smoothShading(4);
        return middleImage;
    }

    private Bitmap smoothShading(int divisor) {
        // Filter the whole package before warping: neighboring tiles share the same relief.
        int width = Math.max(1, image.getWidth() / divisor);
        int height = Math.max(1, image.getHeight() / divisor);
        Bitmap current = image;
        while (current.getWidth() > width || current.getHeight() > height) {
            Bitmap next = Bitmap.createScaledBitmap(current, Math.max(width, current.getWidth() / 2),
                Math.max(height, current.getHeight() / 2), true);
            if (current != image) current.recycle();
            current = next;
        }
        return current;
    }

    @Override public synchronized Tile getTile(int x, int y, int zoom) {
        if (failed || closed) return NO_TILE;
        try { return renderTile(x, y, zoom); }
        catch (RuntimeException error) {
            failed = true;
            android.util.Log.e("ShanjiTerrain", "Tile rendering failed: " + error.getClass().getSimpleName());
            Runnable listener = failureListener;
            if (listener != null) listener.run();
            return NO_TILE;
        }
    }
    private Tile renderTile(int x, int y, int zoom) {
        if (zoom < 11 || zoom > MAX_ZOOM || x < 0 || y < 0 || x >= (1 << zoom) || y >= (1 << zoom)) return NO_TILE;
        double tiles = 1 << zoom;
        if ((x + 1) / tiles < minX || x / tiles > maxX || (y + 1) / tiles < minY || y / tiles > maxY) return NO_TILE;
        int paddedSize = SIZE + TILE_PADDING * 2;
        int paddedRenderSize = paddedSize * RENDER_SIZE / LOGICAL_SIZE;
        Bitmap tile = Bitmap.createBitmap(paddedRenderSize, paddedRenderSize, Bitmap.Config.ARGB_8888);
        try {
            float[] vertices = new float[mesh.length];
            for (int i = 0; i < mesh.length; i += 2) {
                vertices[i] = (float) ((mesh[i] * tiles - x) * LOGICAL_SIZE);
                vertices[i + 1] = (float) ((mesh[i + 1] * tiles - y) * LOGICAL_SIZE);
            }
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            Canvas canvas = new Canvas(tile);
            canvas.scale((float) RENDER_SIZE / LOGICAL_SIZE, (float) RENDER_SIZE / LOGICAL_SIZE);
            canvas.translate(TILE_PADDING, TILE_PADDING);
            // Strengthen the package's existing slope illumination; zero-alpha gaps stay transparent.
            paint.setColorFilter(new ColorMatrixColorFilter(new float[]{
                1,0,0,0,0, 0,1,0,0,0, 0,0,1,0,0, 0,0,0,1.25f,0
            }));
            canvas.drawBitmapMesh(shadingImage(zoom), grid, grid, vertices, 0, null, 0, paint);
            paint.setColorFilter(null);
            double scale = LOGICAL_SIZE * tiles;
            double margin = TILE_PADDING / scale;
            paint.setStyle(Paint.Style.STROKE);
            for (ContourTileGeometry.Line line : contours) {
                boolean major = line.elevation % 100 == 0;
                if (!ContourTileGeometry.visible(line.elevation, zoom)) continue;
                if (line.maxX < x / tiles - margin || line.minX > (x + 1) / tiles + margin
                        || line.maxY < y / tiles - margin || line.minY > (y + 1) / tiles + margin) continue;
                Path path = new Path();
                path.moveTo((float)(line.xy[0] * scale - x * LOGICAL_SIZE), (float)(line.xy[1] * scale - y * LOGICAL_SIZE));
                for (int p = 2; p < line.xy.length; p += 2)
                    path.lineTo((float)(line.xy[p] * scale - x * LOGICAL_SIZE), (float)(line.xy[p + 1] * scale - y * LOGICAL_SIZE));
                paint.setColor(major ? 0xac64503a : 0x7064503a);
                paint.setStrokeWidth(major ? 1.15f : .7f);
                canvas.drawPath(path, paint);
            }
            paint.setTextSize(13); paint.setTextAlign(Paint.Align.CENTER);
            for (ContourTileGeometry.Label label : labels.get(zoom - 11)) {
                if (!label.intersects(x, y)) continue;
                float px = (float)(label.x - x * LOGICAL_SIZE), py = (float)(label.y - y * LOGICAL_SIZE + 4);
                String text = Integer.toString(label.elevation);
                paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(3); paint.setColor(0xe6ffffef);
                canvas.drawText(text, px, py, paint);
                paint.setStyle(Paint.Style.FILL); paint.setColor(0xe6504229);
                canvas.drawText(text, px, py, paint);
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Bitmap filtered = Bitmap.createScaledBitmap(tile, paddedSize, paddedSize, true);
            try {
                Bitmap encoded = Bitmap.createBitmap(filtered, TILE_PADDING, TILE_PADDING, SIZE, SIZE);
                try {
                    if (!encoded.compress(Bitmap.CompressFormat.PNG, 100, output)) throw new IllegalStateException("Tile encoding failed");
                    return new Tile(SIZE, SIZE, output.toByteArray());
                } finally { encoded.recycle(); }
            } finally { filtered.recycle(); }
        } finally { tile.recycle(); }
    }
    @Override public int getTileWidth() { return SIZE; }
    @Override public int getTileHeight() { return SIZE; }
}
