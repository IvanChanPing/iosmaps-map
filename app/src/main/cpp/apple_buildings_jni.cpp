// apple_buildings_jni.cpp — JNI entry for Apple 3D buildings in the web map (Claude 2026-12-01).
// Same body as renderer-core native_jni.cpp decodeBuildings, bound to com.example.applemaps.map.AppleBuildingTiles.
// tiles[i] is placed by placement[3i..3i+2] = scale, offsetX, offsetY into the target tile's units (bldg142.hpp).
// Output: 12-byte vertices (int16 x, int16 y tile units*16384 y-up, uint16 height dm, u8 face, u8 0, u8 r,g,b, u8 0).
#include "bldg142.hpp"
#include <jni.h>
#include <stdexcept>
#include <vector>

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_applemaps_map_AppleBuildingTiles_decodeBuildings(JNIEnv* env, jclass, jobjectArray tiles, jdoubleArray placement) {
    try {
        if (tiles == nullptr || placement == nullptr) throw std::invalid_argument("Missing building tiles");
        const jsize n = env->GetArrayLength(tiles);
        if (env->GetArrayLength(placement) != 3 * n) throw std::invalid_argument("Building placement size");
        std::vector<jdouble> place(static_cast<std::size_t>(3 * n));
        if (n > 0) env->GetDoubleArrayRegion(placement, 0, 3 * n, place.data());
        std::vector<std::uint8_t> mesh;
        for (jsize i = 0; i < n; ++i) {
            auto array = static_cast<jbyteArray>(env->GetObjectArrayElement(tiles, i));
            if (array == nullptr) continue;
            std::vector<std::uint8_t> bytes(static_cast<std::size_t>(env->GetArrayLength(array)));
            env->GetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte*>(bytes.data()));
            env->DeleteLocalRef(array);
            if (env->ExceptionCheck()) return nullptr;
            iosmaps::building_mesh(bytes, {place[3 * i], place[3 * i + 1], place[3 * i + 2]}, mesh);
        }
        auto output = env->NewByteArray(static_cast<jsize>(mesh.size()));
        if (output != nullptr && !mesh.empty())
            env->SetByteArrayRegion(output, 0, static_cast<jsize>(mesh.size()), reinterpret_cast<const jbyte*>(mesh.data()));
        return output;
    } catch (const std::exception& error) {
        auto type = env->FindClass("java/io/IOException");
        if (type != nullptr) env->ThrowNew(type, error.what());
        return nullptr;
    }
}
