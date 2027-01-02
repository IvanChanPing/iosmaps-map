// street_trees.cpp — Apple's 3D street trees for the web map's 3D mode (2026-12-28), JNI for AppleTreeTiles.java.
// Port of iosmaps-core fb76e13: core.cpp (style-58 chapter-100 tail -> tree places) and landmark.cpp (DVas library model +
// DvMt materials -> mesh + ASTC atlas). Only the tree places leave a street-detail tile; its streets are never drawn here.
// Differences from core: the three levels of detail share one vertex / index buffer and one atlas, equal corners are joined
// with a hash map instead of meshoptimizer (same result, no extra library), tree heights above sea level are left out
// because the web map's ground is flat (core: terrain factor G = 0).
// Errors reach Java as IOException. No shared state; called on WebView network threads.
#include "dv3d.hpp"
#include "dvas.hpp"
#include "native_tile.hpp"
#include <jni.h>
#include <zlib.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <stdexcept>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

namespace {
using Bytes = std::vector<std::uint8_t>;

template <class T> void put(Bytes& out, T v) {
    const auto at = out.size(); out.resize(at + sizeof v); std::memcpy(out.data() + at, &v, sizeof v);
}

// One chapter of a VMP4 tile, unpacked (core vmp4.cpp readChapters + payload); empty = the tile has no such chapter.
Bytes chapter(const Bytes& t, unsigned tag) {
    const auto le = [&](std::size_t o, unsigned n) { std::uint32_t v = 0; for (unsigned i = 0; i < n; ++i) v |= std::uint32_t{t[o + i]} << (8 * i); return v; };
    const std::size_t count = le(6, 2);
    if (8 + count * 10 > t.size()) throw iosmaps::DecodeError("invalid chapter table");
    for (std::size_t i = 0; i < count; ++i) {
        const std::size_t e = 8 + i * 10;
        if (le(e, 2) != tag) continue;
        const std::size_t offset = le(e + 2, 4), length = le(e + 6, 4);
        if (offset > t.size() || length == 0 || length > t.size() - offset) throw iosmaps::DecodeError("invalid chapter extent");
        const std::uint8_t* p = t.data() + offset;
        if (p[0] == 0) return Bytes(p + 1, p + length);
        if (p[0] != 1 || length < 5) throw iosmaps::DecodeError("unsupported chapter compression");
        const std::uint32_t size = le(offset + 1, 4);
        if (size > 32u * 1024u * 1024u) throw iosmaps::DecodeError("chapter exceeds memory budget");
        Bytes out(size);
        uLongf produced = size;
        if (uncompress(out.data(), &produced, p + 5, static_cast<uLong>(length - 5)) != Z_OK || produced != size)
            throw iosmaps::DecodeError("invalid compressed chapter");
        return out;
    }
    return {};
}

// Tree places of one style-58 tile: "TRE1", u32 groups; per group u64 model, u64 material map, u32 count, u32 0, then count x
// 7 f32: x, y (tile units, y up), cos / sin of the turn, scale x, y, z (tile units; a tree model is 1 high).
// An area without street detail answers a short non-VMP4 body: no trees.
Bytes treePlaces(const Bytes& tile) {
    std::vector<iosmaps::TreeInstance> all;
    if (tile.size() >= 8 && std::memcmp(tile.data(), "VMP4", 4) == 0) {
        const auto ch = chapter(tile, 100);
        iosmaps::TreeResult trees;
        if (!ch.empty()) iosmaps::read_surface_meshes(ch.data(), ch.size(), &trees);
        if (!trees.error.empty()) throw iosmaps::DecodeError(trees.error);
        all = std::move(trees.instances);
    }
    // Generic library models only (0x11080000...): the trees. Pieces of special buildings have other ids.
    all.erase(std::remove_if(all.begin(), all.end(), [](const auto& t) { return (t.assetKey >> 32) != 0x11080000ull; }), all.end());
    std::stable_sort(all.begin(), all.end(), [](const auto& a, const auto& b) {
        return a.assetKey != b.assetKey ? a.assetKey < b.assetKey : a.materialMapKey < b.materialMapKey; });
    Bytes out{'T', 'R', 'E', '1'};
    put(out, std::uint32_t{0});
    std::uint32_t groups = 0;
    for (std::size_t i = 0; i < all.size();) {
        std::size_t end = i;
        while (end < all.size() && all[end].assetKey == all[i].assetKey && all[end].materialMapKey == all[i].materialMapKey) ++end;
        put(out, all[i].assetKey); put(out, all[i].materialMapKey);
        put(out, static_cast<std::uint32_t>(end - i)); put(out, std::uint32_t{0});
        for (; i < end; ++i) for (const float v : {all[i].x, all[i].y, std::cos(all[i].yaw), std::sin(all[i].yaw), all[i].sx, all[i].sy, all[i].sz}) {
            if (!std::isfinite(v)) throw iosmaps::DecodeError("nonfinite tree");
            put(out, v);
        }
        ++groups;
    }
    std::memcpy(out.data() + 4, &groups, 4);
    return out;
}

// ---- landmark.cpp: DvMt material reader ----
struct In {
    const std::uint8_t* d; std::size_t n, p = 0;
    void need(std::size_t k) const { if (k > n || p > n - k) throw std::runtime_error("DvMt truncated"); }
    std::uint64_t u(unsigned k) { need(k); std::uint64_t v = 0; for (unsigned i = 0; i < k; ++i) v |= std::uint64_t{d[p + i]} << (8 * i); p += k; return v; }
    std::uint64_t varint() {
        std::uint64_t v = 0;
        for (int s = 0; s < 70; s += 7) { const auto b = u(1); v |= (b & 127) << s; if (b < 128) return v; }
        throw std::runtime_error("DvMt varint");
    }
};
std::uint32_t value(In& in, unsigned kind) {   // ARGB for colour kinds 0 / 7, else 0 (skipped by exact size per kind)
    switch (kind) {
        case 0: { const auto r = in.u(1), g = in.u(1), b = in.u(1), a = in.u(1); return std::uint32_t(a << 24 | r << 16 | g << 8 | b); }
        case 7: { const auto r = in.u(1), g = in.u(1), b = in.u(1); return std::uint32_t(0xff000000u | r << 16 | g << 8 | b); }
        case 1: case 4: in.u(1); return 0;
        case 2: case 3: in.u(4); return 0;
        case 5: in.need(8); in.p += 8; return 0;
        case 9: in.need(12); in.p += 12; return 0;
        case 6: { const auto n = in.u(1); in.need(n * 8); in.p += n * 8; return 0; }
        case 8: { const auto n = in.u(1); in.need(n * 7); in.p += n * 7; return 0; }
        default: throw std::runtime_error("unknown DvMt property kind");
    }
}
std::uint32_t properties(In& in, std::uint32_t version, int zoom) {   // key 8 = base colour; consumes the block
    const auto count = in.u(2);
    std::uint32_t colour = 0;
    for (std::uint64_t q = 0; q < count; ++q) {
        const auto kind = unsigned(in.u(1));
        const auto size = version >= 21 ? in.varint() : 0;
        if (kind >= 10) { in.need(size); in.p += size; continue; }
        const auto key = in.u(1), flag = in.u(1);
        const auto ranges = flag == 0 ? 1 : in.u(1);
        std::uint32_t first = 0, inRange = 0;
        for (std::uint64_t r = 0; r < ranges; ++r) {
            int start = 0, end = 24;
            if (flag != 0) { start = int(in.u(1)); end = int(in.u(1)); }
            const auto v = value(in, kind);
            if (key == 8 && (kind == 0 || kind == 7)) {
                if (r == 0) first = v;
                if (inRange == 0 && zoom >= start && zoom <= end) inRange = v;
            }
        }
        if (key == 8 && (kind == 0 || kind == 7)) colour = inRange ? inRange : first;
    }
    return colour;
}
std::uint32_t walk(In& in, int zoom) {   // header, sheet, every variant; returns the sheet's colour
    if (in.n < 20 || std::memcmp(in.d, "DvMt", 4) != 0) throw std::runtime_error("not a DvMt material");
    in.p = 4;
    const auto version = std::uint32_t(in.u(4));
    in.u(8); in.u(2);
    const auto sheet = properties(in, version, zoom);
    const auto count = in.u(2);
    for (std::uint64_t m = 0; m < count; ++m) {
        if (version >= 19) in.u(2);
        const auto pairs = in.u(2);
        in.need(pairs * 6); in.p += pairs * 6;
        properties(in, version, zoom);
        if (version >= 20) in.varint();
    }
    return sheet;
}
int le24(const Bytes& b, std::size_t o) { return b[o] | b[o + 1] << 8 | b[o + 2] << 16; }
Bytes firstTexture(const Bytes& dvmt) {   // texture 0 (diffuse) when it is an ASTC 8x8 file, else empty
    try {
        In in{dvmt.data(), dvmt.size()};
        walk(in, 16);
        if (in.p >= in.n || in.u(1) == 0) return {};
        in.u(4);
        const auto format = in.u(1);
        in.u(1);
        const auto length = in.varint();
        if (format != 1 || length < 16 || length > in.n - in.p) return {};
        const std::uint8_t* f = in.d + in.p;
        const bool astc8 = f[0] == 0x13 && f[1] == 0xab && f[2] == 0xa1 && f[3] == 0x5c && f[4] == 8 && f[5] == 8 && f[6] == 1;
        return astc8 ? Bytes(f, f + length) : Bytes{};
    } catch (const std::exception&) { return {}; }
}

int mapIndex(const iosmaps::DvasModel& m, std::uint64_t map) {
    int mi = -1;
    for (std::size_t i = 0; i < m.mapIds.size(); ++i) if (m.mapIds[i] == map) mi = int(i);
    return mi;
}
std::vector<std::uint64_t> modelMaterials(const iosmaps::DvasModel& m, std::uint64_t map) {
    const int mi = mapIndex(m, map);
    std::vector<std::uint64_t> ids;
    for (const auto& lod : m.lods) for (const auto& p : lod.parts) for (const auto& b : p.materials)
        if (b.first == mi && std::find(ids.begin(), ids.end(), m.materialIds[b.second]) == ids.end()) ids.push_back(m.materialIds[b.second]);
    return ids;
}

struct Vertex { float x, y, z; std::int8_t nx, ny, nz, tex; std::uint8_t r, g, b, a; float u, v; };
static_assert(sizeof(Vertex) == 28, "28-byte tree vertex");

// One tree model for one material map: "TRM1", u32 vertices, u32 indices, u32 atlas width, height, bytes, f32 lo[3], hi[3],
// 3 x (u32 first index, u32 index count) for the levels 0 (finest) .. 2, vertices (28 bytes), u16 indices (padded to 4),
// ASTC 8x8 blocks.
Bytes treeModel(const iosmaps::DvasModel& m, std::uint64_t map, const std::vector<std::uint64_t>& ids, const std::vector<Bytes>& materials) {
    const int mi = mapIndex(m, map);
    if (mi < 0 || m.lods.empty()) throw std::runtime_error("model binds nothing for this material map");
    // Textures stacked top to bottom; narrower rows repeat their last block; rects = u0, v0, du, dv, half a texel inside.
    std::vector<Bytes> textures;
    std::vector<std::uint32_t> argb;
    for (const auto& b : materials) {
        textures.push_back(firstTexture(b));
        In in{b.data(), b.size()};
        const auto colour = walk(in, 16);
        argb.push_back(colour ? colour : textures.back().empty() ? 0xff808080u : 0xffffffffu);
    }
    std::vector<float> rects(ids.size() * 4, 0.f);
    int width = 0, height = 0;
    for (auto& t : textures) {
        if (t.empty()) continue;
        const int w = le24(t, 7), h = le24(t, 10);
        if (w <= 0 || h <= 0 || w % 8 || h % 8 || t.size() != std::size_t(16 + (w / 8) * (h / 8) * 16) || height + h > 8192) { t.clear(); continue; }
        width = std::max(width, w); height += h;
    }
    const int bw = width / 8;
    Bytes atlas(std::size_t(bw) * std::size_t(height / 8) * 16);
    int y = 0;
    for (std::size_t i = 0; i < textures.size(); ++i) {
        const auto& t = textures[i];
        if (t.empty()) continue;
        const int w = le24(t, 7), h = le24(t, 10), tw = w / 8;
        for (int r = 0; r < h / 8; ++r) for (int c = 0; c < bw; ++c)
            std::memcpy(atlas.data() + (std::size_t(y / 8 + r) * bw + c) * 16, t.data() + 16 + (std::size_t(r) * tw + std::min(c, tw - 1)) * 16, 16);
        rects[i * 4] = 0.5f / width; rects[i * 4 + 1] = (y + 0.5f) / height;
        rects[i * 4 + 2] = (w - 1.f) / width; rects[i * 4 + 3] = (h - 1.f) / height;
        y += h;
    }
    std::vector<Vertex> vertices;
    std::vector<std::uint16_t> indices;
    std::array<std::uint32_t, 6> ranges{};
    std::unordered_map<std::string, std::uint16_t> seen;   // equal corners once, as core does with meshoptimizer
    for (int lod = 0; lod < 3; ++lod) {
        ranges[std::size_t(lod * 2)] = std::uint32_t(indices.size());
        for (const auto& p : m.lods[std::size_t(std::min(lod, int(m.lods.size()) - 1))].parts) {
            int mat = -1;
            for (const auto& b : p.materials) if (b.first == mi) mat = b.second;
            if (mat < 0) continue;
            std::uint32_t colour = 0xff808080u; const float* rect = nullptr;
            for (std::size_t i = 0; i < ids.size(); ++i) if (ids[i] == m.materialIds[std::size_t(mat)]) {
                colour = argb[i];
                if (rects[i * 4 + 2] > 0.f && p.uvs.size() == p.positions.size() / 3 * 2) rect = &rects[i * 4];
            }
            for (const std::size_t v : p.indices) {
                const auto sn = [](float f) { return std::int8_t(std::lround(std::clamp(f, -1.f, 1.f) * 127.f)); };
                Vertex o{};
                o.x = p.positions[v * 3]; o.y = p.positions[v * 3 + 1]; o.z = p.positions[v * 3 + 2];
                o.nx = sn(p.normals[v * 3]); o.ny = sn(p.normals[v * 3 + 1]); o.nz = sn(p.normals[v * 3 + 2]); o.tex = rect ? 127 : 0;
                o.r = std::uint8_t(colour >> 16); o.g = std::uint8_t(colour >> 8); o.b = std::uint8_t(colour); o.a = 255;
                o.u = rect ? rect[0] + std::clamp(p.uvs[v * 2], 0.f, 1.f) * rect[2] : 0.f;
                o.v = rect ? rect[1] + std::clamp(p.uvs[v * 2 + 1], 0.f, 1.f) * rect[3] : 0.f;
                std::string key(sizeof o, '\0'); std::memcpy(&key[0], &o, sizeof o);
                const auto found = seen.find(key);
                if (found != seen.end()) { indices.push_back(found->second); continue; }
                if (vertices.size() >= 65535) throw std::runtime_error("tree model too large");
                const auto at = std::uint16_t(vertices.size());
                seen.emplace(std::move(key), at); vertices.push_back(o); indices.push_back(at);
            }
        }
        ranges[std::size_t(lod * 2 + 1)] = std::uint32_t(indices.size()) - ranges[std::size_t(lod * 2)];
    }
    if (vertices.empty()) throw std::runtime_error("tree model has no triangles for this map");
    float lo[3] = {vertices[0].x, vertices[0].y, vertices[0].z}, hi[3] = {lo[0], lo[1], lo[2]};
    for (const auto& v : vertices) { const float at[3] = {v.x, v.y, v.z}; for (int k = 0; k < 3; ++k) { lo[k] = std::min(lo[k], at[k]); hi[k] = std::max(hi[k], at[k]); } }
    Bytes out{'T', 'R', 'M', '1'};
    for (const auto n : {std::uint32_t(vertices.size()), std::uint32_t(indices.size()), std::uint32_t(width), std::uint32_t(height), std::uint32_t(atlas.size())}) put(out, n);
    for (const float v : lo) put(out, v);
    for (const float v : hi) put(out, v);
    for (const auto r : ranges) put(out, r);
    const auto bytes = [&](const void* p, std::size_t n) { const auto* b = static_cast<const std::uint8_t*>(p); out.insert(out.end(), b, b + n); };
    bytes(vertices.data(), vertices.size() * sizeof(Vertex));
    bytes(indices.data(), indices.size() * 2);
    if (indices.size() % 2) put(out, std::uint16_t{0});
    out.insert(out.end(), atlas.begin(), atlas.end());
    return out;
}

Bytes fromJava(JNIEnv* env, jbyteArray a) {
    if (a == nullptr) throw std::invalid_argument("missing bytes");
    Bytes b(static_cast<std::size_t>(env->GetArrayLength(a)));
    if (!b.empty()) env->GetByteArrayRegion(a, 0, static_cast<jsize>(b.size()), reinterpret_cast<jbyte*>(b.data()));
    return b;
}
jbyteArray toJava(JNIEnv* env, const Bytes& b) {
    auto a = env->NewByteArray(static_cast<jsize>(b.size()));
    if (a != nullptr) env->SetByteArrayRegion(a, 0, static_cast<jsize>(b.size()), reinterpret_cast<const jbyte*>(b.data()));
    return a;
}
template <class F> auto guarded(JNIEnv* env, F f) -> decltype(f()) {
    try { return f(); }
    catch (const std::exception& e) {
        if (auto type = env->FindClass("java/io/IOException")) env->ThrowNew(type, e.what());
        return nullptr;
    }
}
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_applemaps_map_AppleTreeTiles_decodePlaces(JNIEnv* env, jclass, jbyteArray tile) {
    return guarded(env, [&] { return toJava(env, treePlaces(fromJava(env, tile))); });
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_example_applemaps_map_AppleTreeTiles_materials(JNIEnv* env, jclass, jbyteArray model, jlong map) {
    return guarded(env, [&] {
        const auto b = fromJava(env, model);
        const auto ids = modelMaterials(iosmaps::decode_dvas(b.data(), b.size()), static_cast<std::uint64_t>(map));
        auto out = env->NewLongArray(static_cast<jsize>(ids.size()));
        if (out != nullptr && !ids.empty()) env->SetLongArrayRegion(out, 0, static_cast<jsize>(ids.size()), reinterpret_cast<const jlong*>(ids.data()));
        return out;
    });
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_applemaps_map_AppleTreeTiles_buildModel(JNIEnv* env, jclass, jbyteArray model, jlong map, jobjectArray materials) {
    return guarded(env, [&] {
        const auto b = fromJava(env, model);
        const auto decoded = iosmaps::decode_dvas(b.data(), b.size());
        const auto ids = modelMaterials(decoded, static_cast<std::uint64_t>(map));   // same order as materials() gave Java
        if (materials == nullptr || env->GetArrayLength(materials) != static_cast<jsize>(ids.size())) throw std::invalid_argument("tree material count");
        std::vector<Bytes> sheets;
        for (jsize i = 0; i < static_cast<jsize>(ids.size()); ++i) {
            auto a = static_cast<jbyteArray>(env->GetObjectArrayElement(materials, i));
            sheets.push_back(fromJava(env, a));
            env->DeleteLocalRef(a);
        }
        return toJava(env, treeModel(decoded, static_cast<std::uint64_t>(map), ids, sheets));
    });
}
