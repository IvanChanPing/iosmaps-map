cmake_minimum_required(VERSION 3.22.1)
project(smallissues LANGUAGES CXX)
# Existing phone ABI policy is arm64 in both apps. Reuse iosmaps-core's Cargo staticlib integration.
# Future Android builds compile Rust policies once, then package this thin JNI library; no network/runtime fetch.
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "smallissues: unsupported Android ABI ${ANDROID_ABI}")
endif()
set(POLICY_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../ui-policy")
set(POLICY_TARGET aarch64-linux-android)
find_program(POLICY_CARGO cargo HINTS "$ENV{CARGO_HOME}/bin" "$ENV{HOME}/.cargo/bin" REQUIRED)
set(POLICY_LIB "${CMAKE_CURRENT_BINARY_DIR}/cargo/${POLICY_TARGET}/release/libsmallissues.a")
add_custom_command(OUTPUT "${POLICY_LIB}"
    COMMAND "${CMAKE_COMMAND}" -E env "CARGO_TARGET_DIR=${CMAKE_CURRENT_BINARY_DIR}/cargo"
        "${POLICY_CARGO}" build --release --locked --target ${POLICY_TARGET} --manifest-path "${POLICY_ROOT}/Cargo.toml"
    DEPENDS "${POLICY_ROOT}/Cargo.toml" "${POLICY_ROOT}/Cargo.lock" "${POLICY_ROOT}/src/lib.rs" "${POLICY_ROOT}/src/small_issues.rs"
    VERBATIM)
add_custom_target(smallissues_rust DEPENDS "${POLICY_LIB}")
add_library(smallissues SHARED bridge.cpp)
add_dependencies(smallissues smallissues_rust)
target_compile_features(smallissues PRIVATE cxx_std_17)
target_link_libraries(smallissues PRIVATE "${POLICY_LIB}" log android dl m)
