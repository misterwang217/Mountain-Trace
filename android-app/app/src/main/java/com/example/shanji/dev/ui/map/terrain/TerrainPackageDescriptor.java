package com.example.shanji.dev.ui.map.terrain;

import java.security.MessageDigest;
import org.json.JSONObject;

/** Supported bounded package contract. Validation happens before image allocation or conversion. */
public final class TerrainPackageDescriptor {
    public final String directory, id, name, attribution, sourceKind, verticalReference;
    public final String manifestSha256, hillshadeSha256, contoursSha256;
    public final double west, south, east, north;
    public final int width, height, minZoom, maxZoom, contourPaths;

    private TerrainPackageDescriptor(String directory, byte[] bytes) throws Exception {
        if (!validDirectory(directory)) throw new IllegalArgumentException("Invalid terrain directory");
        this.directory = directory; manifestSha256 = sha256(bytes);
        JSONObject value = new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
        if (integer(value,"schema") != 2 || !"EPSG:4326".equals(text(value,"crs"))
                || !"outer-edges".equals(text(value,"pixelReference"))
                || !"vector-per-zoom".equals(text(value,"contourRendering"))
                || integer(value,"contourIntervalM") != 20)
            throw new IllegalArgumentException("Unsupported terrain format");
        id = text(value,"packageId");
        if (!id.matches("[a-z0-9][a-z0-9-]{0,63}")) throw new IllegalArgumentException("Invalid terrain id");
        name = text(value,"displayName");
        if (name.length() > 80) throw new IllegalArgumentException("Terrain name too long");
        attribution = text(value,"attribution");
        sourceKind = text(value,"sourceKind"); verticalReference = text(value,"verticalReference");
        if (!(sourceKind.equals("DSM") || sourceKind.equals("DTM"))) throw new IllegalArgumentException("Unknown terrain source kind");
        text(value,"source"); hash(value,"sourceSha256");
        width = integer(value,"width"); height = integer(value,"height");
        if (width < 2 || height < 2 || width > 2048 || height > 2048)
            throw new IllegalArgumentException("Unsupported terrain dimensions");
        minZoom = integer(value,"minZoom"); maxZoom = integer(value,"maxZoom");
        // Current mesh tolerance and renderer have only been checked at these zooms.
        if (minZoom != 11 || maxZoom != 16) throw new IllegalArgumentException("Unsupported terrain zoom range");
        contourPaths = integer(value,"contourPaths");
        if (contourPaths < 0 || contourPaths > 5000) throw new IllegalArgumentException("Unsupported contour count");
        JSONObject bounds = value.getJSONObject("bounds");
        west = number(bounds,"west"); east = number(bounds,"east");
        south = number(bounds,"south"); north = number(bounds,"north");
        if (!(west < east && south < north && west >= -180 && east <= 180 && south > -85 && north < 85))
            throw new IllegalArgumentException("Invalid terrain bounds");
        hillshadeSha256 = hash(value,"hillshadeSha256"); contoursSha256 = hash(value,"contoursSha256");
    }
    public static TerrainPackageDescriptor parse(String directory, byte[] bytes) throws Exception {
        if (bytes.length > 65536) throw new IllegalArgumentException("Terrain manifest too large");
        return new TerrainPackageDescriptor(directory,bytes);
    }
    public static boolean validDirectory(String directory) {
        return directory != null && directory.length() <= 200 && directory.matches("[a-z0-9-]+(/[a-z0-9-]+)*");
    }
    static String text(JSONObject value,String key) throws Exception {
        Object raw = value.get(key);
        if (!(raw instanceof String) || ((String)raw).trim().isEmpty() || ((String)raw).length() > 4096)
            throw new IllegalArgumentException("Invalid terrain text: " + key);
        return (String)raw;
    }
    static double number(JSONObject value,String key) throws Exception {
        Object raw = value.get(key);
        if (!(raw instanceof Number) || !Double.isFinite(((Number)raw).doubleValue()))
            throw new IllegalArgumentException("Invalid terrain number: " + key);
        return ((Number)raw).doubleValue();
    }
    static int integer(JSONObject value,String key) throws Exception {
        double raw = number(value,key);
        if (raw != Math.rint(raw) || raw < Integer.MIN_VALUE || raw > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid terrain integer: " + key);
        return (int)raw;
    }
    static String hash(JSONObject value,String key) throws Exception {
        String hash = text(value,key);
        if (!hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid terrain hash");
        return hash;
    }
    public static String sha256(byte[] bytes) throws Exception {
        StringBuilder hash = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) hash.append(String.format(java.util.Locale.ROOT,"%02x",b & 255));
        return hash.toString();
    }
}
