#include <jni.h>
#include <sched.h>
#include <cerrno>
#include <string>
#include <vector>

namespace {
std::string describe(const cpu_set_t &set) {
    std::string out;
    for (int i = 0; i < CPU_SETSIZE; ++i) {
        if (CPU_ISSET(i, &set)) {
            if (!out.empty()) out += ',';
            out += std::to_string(i);
        }
    }
    return out.empty() ? "empty" : out;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_example_voicepitchlooper_DspCpuAffinity_nativeApply(JNIEnv *env, jobject, jintArray cpus) {
    // pid 0 means this calling thread, not the whole app. Never touch other threads.
    cpu_set_t before{}, request{}, after{};
    const int beforeRc = sched_getaffinity(0, sizeof(before), &before);
    const int beforeErr = beforeRc == 0 ? 0 : errno;
    if (beforeRc != 0) {
        std::string result = "action=fallback reason=get_before errno=" + std::to_string(beforeErr);
        return env->NewStringUTF(result.c_str());
    }
    if (!cpus) return env->NewStringUTF("action=fallback reason=null_request");
    const jsize n = env->GetArrayLength(cpus);
    if (n <= 0 || n > CPU_SETSIZE) return env->NewStringUTF("action=fallback reason=invalid_request");
    std::vector<jint> ids(n);
    env->GetIntArrayRegion(cpus, 0, n, ids.data());
    if (env->ExceptionCheck()) return nullptr;
    CPU_ZERO(&request);
    for (auto id : ids) {
        if (id < 0 || id >= CPU_SETSIZE) return env->NewStringUTF("action=fallback reason=invalid_cpu");
        CPU_SET(id, &request);
    }
    const int setRc = sched_setaffinity(0, sizeof(request), &request);
    const int setErr = setRc == 0 ? 0 : errno;
    const int afterRc = sched_getaffinity(0, sizeof(after), &after);
    const int afterErr = afterRc == 0 ? 0 : errno;
    std::string result = std::string("action=") + (setRc == 0 ? "applied" : "rejected") +
        " set_errno=" + std::to_string(setErr) + " before=" + describe(before) +
        " effective=" + (afterRc == 0 ? describe(after) : "NA") +
        " get_errno=" + std::to_string(afterErr);
    return env->NewStringUTF(result.c_str());
}
