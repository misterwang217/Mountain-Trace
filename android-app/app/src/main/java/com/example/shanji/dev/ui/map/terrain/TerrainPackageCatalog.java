package com.example.shanji.dev.ui.map.terrain;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** APK-bundled package index only. No downloads, imports, storage writes or location access. */
public final class TerrainPackageCatalog {
    private TerrainPackageCatalog() {}
    public static TerrainPackageDescriptor loadDefault(Context context) throws Exception {
        return readDefault(context, readAsset(context,"terrain/catalog.json",65536));
    }
    public static TerrainPackageDescriptor readDefault(Context context,byte[] bytes) throws Exception {
        if (bytes.length > 65536) throw new IllegalArgumentException("Terrain catalog too large");
        JSONObject catalog = new JSONObject(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
        if (TerrainPackageDescriptor.integer(catalog,"schema") != 1) throw new IllegalArgumentException("Unsupported terrain catalog");
        String defaultId = TerrainPackageDescriptor.text(catalog,"defaultPackageId");
        JSONArray packages = catalog.getJSONArray("packages");
        if (packages.length() < 1 || packages.length() > 32) throw new IllegalArgumentException("Unsupported terrain catalog size");
        Set<String> ids = new HashSet<>(), directories = new HashSet<>();
        String selectedDirectory = null, selectedHash = null;
        for (int i = 0; i < packages.length(); i++) {
            JSONObject item = packages.getJSONObject(i);
            String id = TerrainPackageDescriptor.text(item,"id"), directory = TerrainPackageDescriptor.text(item,"directory");
            String digest = TerrainPackageDescriptor.hash(item,"manifestSha256");
            if (!id.matches("[a-z0-9][a-z0-9-]{0,63}") || !TerrainPackageDescriptor.validDirectory(directory)
                    || !directory.startsWith("terrain/") || !ids.add(id) || !directories.add(directory))
                throw new IllegalArgumentException("Invalid or duplicate terrain catalog entry");
            if (id.equals(defaultId)) { selectedDirectory = directory; selectedHash = digest; }
        }
        if (selectedDirectory == null) throw new IllegalArgumentException("Default terrain package missing");
        TerrainPackageDescriptor selected = readDescriptor(context,selectedDirectory,selectedHash);
        if (!selected.id.equals(defaultId)) throw new IllegalArgumentException("Terrain package id mismatch");
        return selected;
    }
    public static TerrainPackageDescriptor readDescriptor(Context context,String directory,String expectedHash) throws Exception {
        if (!TerrainPackageDescriptor.validDirectory(directory)) throw new IllegalArgumentException("Invalid terrain directory");
        byte[] bytes = readAsset(context,directory + "/manifest.json",65536);
        if (expectedHash != null && !TerrainPackageDescriptor.sha256(bytes).equals(expectedHash))
            throw new IllegalArgumentException("Terrain manifest hash mismatch");
        return TerrainPackageDescriptor.parse(directory,bytes);
    }
    public static byte[] readAsset(Context context,String path,int limit) throws java.io.IOException {
        try (InputStream input = context.getAssets().open(path)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > limit) throw new java.io.IOException("Terrain asset exceeds supported size");
                output.write(buffer,0,count);
            }
            return output.toByteArray();
        }
    }
}
