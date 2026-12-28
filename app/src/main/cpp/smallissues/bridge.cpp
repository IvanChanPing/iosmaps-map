// Counted numeric JNI adapter reused from iosmaps-core. No Android objects or references cross into Rust.
// Invocation: SmallIssues.values; contract: at most four result values, checked before allocating the Java array.
// Verification: shared Rust ABI tests; Android package/link acceptance is separate.
#include <jni.h>
#include <cstddef>
#include <cstdint>
#include <vector>
extern "C" std::size_t ui_policy(std::uint32_t, const double*, std::size_t, double*, std::size_t);
extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_iosmaps_rea_SmallIssues_values(JNIEnv* env, jobject, jint kind, jdoubleArray values) {
    if (!values) return env->NewDoubleArray(0);
    std::vector<double> input(static_cast<std::size_t>(env->GetArrayLength(values)));
    if (!input.empty()) env->GetDoubleArrayRegion(values, 0, static_cast<jsize>(input.size()), input.data());
    if (env->ExceptionCheck()) return nullptr;
    double output[4]{};
    const auto count = ui_policy(static_cast<std::uint32_t>(kind), input.data(), input.size(), output, 4);
    if (count > 4) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Rust UI policy result exceeds ABI capacity");
        return nullptr;
    }
    auto result = env->NewDoubleArray(static_cast<jsize>(count));
    if (result && count) env->SetDoubleArrayRegion(result, 0, static_cast<jsize>(count), output);
    return result;
}
