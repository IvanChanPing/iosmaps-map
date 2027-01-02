package com.example.applemaps.map;

import com.google.protobuf.CodedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AppleBuildingTiles — Apple's 3D buildings for the web map (Claude 2026-12-01).
 * Fetches style-73 BUILDINGS_V2 tiles exactly like iosmaps-rea renderer-core android-demo NativeTileClient
 * (geo manifest -> token + style-73 tileset url/version; Maps-Tile-X/Y/Z + Maps-Tile-Style headers;
 * Maps-Auth-Token = base64 HMAC-SHA256(key = SHA-512("4cjLaD4jGRwlQ9U" + token), version)) and decodes them with the
 * native bldg142 decoder into a GPU triangle list for one z15 tile (vertex layout in apple_buildings_jni.cpp).
 * Called from the WebView network thread (ConsumerMapController.shouldInterceptRequest, path /__iosmaps/bldg/z/x/y).
 * Memory cache only (LRU, at most 96 decoded tiles and 64 MB). Errors reach the existing diagnostic caller.
 */
final class AppleBuildingTiles {
    static final String MANIFEST = "https://gspe35-ssl.ls.apple.com/geo_manifest/dynamic/config?application=geod&application_version=1&country_code=US&hardware=iPhone17,1&os=ios&os_build=24B156&os_version=27.2.1";
    private static final int MAX_RESPONSE = 16 * 1024 * 1024;
    static final int ZOOM = 15;
    private static final boolean NATIVE;
    static {
        boolean ok;
        try { System.loadLibrary("apple_buildings"); ok = true; } catch (Throwable error) { ok = false; }
        NATIVE = ok;
    }
    private static native byte[] decodeBuildings(byte[][] tiles, double[] placement) throws IOException;

    private static String base, version, authorization;
    private static int generation;
    private static final long CACHE_BYTES = 64_000_000L;
    private static long cachedBytes;
    private static final Map<String, byte[]> CACHE = new LinkedHashMap<>(128, 0.75f, true);

    private AppleBuildingTiles() { }

    static boolean nativeAvailable() { return NATIVE; }

    /** Decoded building mesh of one z15 tile (possibly empty), from cache or network + native decode. */
    static byte[] mesh(int z, int x, int y) throws IOException {
        if (!NATIVE) throw new IOException("native decoder missing");
        if (z != ZOOM || x < 0 || y < 0 || x >= (1 << z) || y >= (1 << z)) throw new IOException("bad tile " + z + "/" + x + "/" + y);
        String key = z + "/" + x + "/" + y;
        synchronized (CACHE) { byte[] hit = CACHE.get(key); if (hit != null) return hit; }
        int seen;
        synchronized (AppleBuildingTiles.class) { if (authorization == null) refresh(); seen = generation; }
        byte[] tile;
        try { tile = request(base(), x, y, z); }
        catch (AuthenticationExpired expired) {
            synchronized (AppleBuildingTiles.class) { if (generation == seen) refresh(); }
            tile = request(base(), x, y, z);
        }
        byte[] mesh = decodeBuildings(new byte[][] { tile }, new double[] { 1, 0, 0 });
        if (mesh == null) mesh = new byte[0];
        retain(key, mesh);
        return mesh;
    }

    /** Purpose: bound decoded mesh retention by bytes as well as tile count.
     * Invocation: successful mesh preparation; callers still receive oversized uncached meshes.
     * Contract: the same lock protects LRU order and byte accounting, including concurrent same-key loads.
     * Verification: source checks; GitHub compilation and device memory acceptance pending. */
    private static void retain(String key, byte[] mesh) {
        synchronized (CACHE) {
            if (mesh.length > CACHE_BYTES) return;
            byte[] old = CACHE.put(key, mesh);
            cachedBytes += mesh.length - (old == null ? 0L : old.length);
            var entries = CACHE.entrySet().iterator();
            while ((cachedBytes > CACHE_BYTES || CACHE.size() > 96) && entries.hasNext()) {
                cachedBytes -= entries.next().getValue().length;
                entries.remove();
            }
        }
    }

    private static synchronized String base() { return base; }

    private static byte[] request(String address, int x, int y, int z) throws IOException {
        String tileVersion, auth;
        synchronized (AppleBuildingTiles.class) { tileVersion = version; auth = authorization; }
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        try {
            connection.setConnectTimeout(20000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("Maps-Tile-X", Integer.toString(x));
            connection.setRequestProperty("Maps-Tile-Y", Integer.toString(y));
            connection.setRequestProperty("Maps-Tile-Z", Integer.toString(z));
            String query = new URL(address).getQuery();
            connection.setRequestProperty("Maps-Tile-Style", (query == null ? "" : query + "&")
                    + "style=73&size=2&scale=0&v=" + tileVersion);
            connection.setRequestProperty("Maps-Auth-Token", auth);
            return read(connection, "s73 " + z + "/" + x + "/" + y);
        } finally { connection.disconnect(); }
    }

    private static byte[] read(HttpURLConnection connection, String what) throws IOException {
        int status = connection.getResponseCode();
        if (status == 401 || status == 403) throw new AuthenticationExpired("HTTP " + status + " " + what);
        if (status != 200) throw new IOException("HTTP " + status + " " + what);
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (count > MAX_RESPONSE - output.size()) throw new IOException("response too large " + what);
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    /** Geo manifest -> auth token and the style-73 tileset (same parse as NativeTileClient.refresh). */
    private static void refresh() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(MANIFEST).openConnection();
        byte[] manifest;
        try { connection.setConnectTimeout(20000); connection.setReadTimeout(20000); manifest = read(connection, "manifest"); }
        finally { connection.disconnect(); }
        CodedInputStream input = CodedInputStream.newInstance(manifest);
        String token = null;
        List<byte[]> candidates = new ArrayList<>();
        for (int tag; (tag = input.readTag()) != 0;) {
            if (tag == 18) candidates.add(input.readByteArray());
            else if (tag == 242) token = input.readStringRequireUtf8();
            else if (!input.skipField(tag)) throw new IOException("Invalid manifest field");
        }
        if (token == null) throw new IOException("manifest lacks authorization");
        for (byte[] candidate : candidates) {
            CodedInputStream tile = CodedInputStream.newInstance(candidate);
            String url = null;
            int style = -1, scale = -1, size = -1;
            List<byte[]> versions = new ArrayList<>();
            for (int tag; (tag = tile.readTag()) != 0;) {
                switch (tag) {
                    case 10: url = tile.readStringRequireUtf8(); break;
                    case 24: style = tile.readUInt32(); break;
                    case 42: versions.add(tile.readByteArray()); break;
                    case 48: scale = tile.readUInt32(); break;
                    case 56: size = tile.readUInt32(); break;
                    default: if (!tile.skipField(tag)) throw new IOException("Invalid tileset field");
                }
            }
            if (style != 73 || scale != 0 || size != 2 || url == null || versions.isEmpty()) continue;
            URL selected = new URL(url);
            if (!"https".equals(selected.getProtocol()) || !selected.getHost().endsWith(".ls.apple.com")) throw new IOException("unsupported tileset host");
            CodedInputStream valid = CodedInputStream.newInstance(versions.get(0));
            long identifier = -1;
            for (int tag; (tag = valid.readTag()) != 0;) {
                if (tag == 8) identifier = Integer.toUnsignedLong(valid.readUInt32());
                else if (!valid.skipField(tag)) throw new IOException("Invalid version field");
            }
            if (identifier < 0) throw new IOException("style-73 tileset lacks version");
            String nextVersion = Long.toString(identifier);
            try {
                byte[] key = MessageDigest.getInstance("SHA-512").digest(("4cjLaD4jGRwlQ9U" + token).getBytes(StandardCharsets.UTF_8));
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                authorization = Base64.getEncoder().encodeToString(mac.doFinal(nextVersion.getBytes(StandardCharsets.UTF_8)));
            } catch (GeneralSecurityException error) { throw new IOException("authorization unavailable", error); }
            base = url;
            version = nextVersion;
            generation++;
            return;
        }
        throw new IOException("manifest has no style-73 buildings tileset");
    }

    private static final class AuthenticationExpired extends IOException { AuthenticationExpired(String m) { super(m); } }
}
