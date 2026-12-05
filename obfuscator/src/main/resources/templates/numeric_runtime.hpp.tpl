#pragma once
#include <jni.h>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <type_traits>

#if defined(_MSC_VER)
#define J2CPP_FORCEINLINE __forceinline
#define J2CPP_NOINLINE __declspec(noinline)
#else
#define J2CPP_FORCEINLINE inline __attribute__((always_inline))
#define J2CPP_NOINLINE __attribute__((noinline))
#endif
namespace j2cpp::numeric {
template<class T, class U> inline T fromBits(U bits) {
    static_assert(sizeof(T) == sizeof(U));
    T value; std::memcpy(&value, &bits, sizeof(value)); return value;
}
template<class T> using Unsigned = std::make_unsigned_t<T>;
template<class T> inline T add(T a, T b) { return fromBits<T>(Unsigned<T>(Unsigned<T>(a) + Unsigned<T>(b))); }
template<class T> inline T sub(T a, T b) { return fromBits<T>(Unsigned<T>(Unsigned<T>(a) - Unsigned<T>(b))); }
template<class T> inline T mul(T a, T b) { return fromBits<T>(Unsigned<T>(Unsigned<T>(a) * Unsigned<T>(b))); }
template<class T> inline T neg(T a) { return sub(T(0), a); }
template<class T, class U> inline T narrow(U a) { return fromBits<T>(static_cast<Unsigned<T>>(a)); }
template<class T> inline T div(T a, T b) {
    if (a == std::numeric_limits<T>::min() && b == T(-1)) return a;
    return a / b;
}
template<class T> inline T rem(T a, T b) {
    if (a == std::numeric_limits<T>::min() && b == T(-1)) return 0;
    return a % b;
}
template<class T> inline T shl(T a, jint n) {
    return fromBits<T>(Unsigned<T>(Unsigned<T>(a) << (n & (sizeof(T) * 8 - 1))));
}
template<class T> inline T ushr(T a, jint n) {
    return fromBits<T>(Unsigned<T>(Unsigned<T>(a) >> (n & (sizeof(T) * 8 - 1))));
}
template<class T> inline T shr(T a, jint n) {
    unsigned shift = n & (sizeof(T) * 8 - 1);
    if (shift == 0) return a;
    auto bits = Unsigned<T>(a) >> shift;
    if (a < 0) bits |= Unsigned<T>(~Unsigned<T>(0)) << (sizeof(T) * 8 - shift);
    return fromBits<T>(Unsigned<T>(bits));
}
template<class T, class F> inline T fpToInt(F value) {
    if (std::isnan(value)) return 0;
    if (value >= static_cast<F>(std::numeric_limits<T>::max())) return std::numeric_limits<T>::max();
    if (value <= static_cast<F>(std::numeric_limits<T>::min())) return std::numeric_limits<T>::min();
    return static_cast<T>(value);
}
inline void divideByZero(JNIEnv* env) {
    jclass cls = env->FindClass("java/lang/ArithmeticException");
    if (cls) { env->ThrowNew(cls, "/ by zero"); env->DeleteLocalRef(cls); }
}
J2CPP_NOINLINE inline void throwException(JNIEnv* env, const char* type, const char* message) {
    jclass cls = env->FindClass(type);
    if (cls) { env->ThrowNew(cls, message); env->DeleteLocalRef(cls); }
}
struct ArrayView {
    jarray object = nullptr;
    void* data = nullptr;
    jint length = -1;
    char kind = 0;
    J2CPP_FORCEINLINE bool notNull(JNIEnv* env) const {
        if (length >= 0) return true;
        throwException(env, "java/lang/NullPointerException", "null array"); return false;
    }
    J2CPP_FORCEINLINE bool check(JNIEnv* env, jint index) const {
        if (!notNull(env)) return false;
        if (static_cast<uint32_t>(index) < static_cast<uint32_t>(length)) return true;
        throwException(env, "java/lang/ArrayIndexOutOfBoundsException", "array index out of bounds"); return false;
    }
    jint loadByte(jint index) const {
        return kind == 'Z' ? static_cast<jboolean*>(data)[index] : static_cast<jbyte*>(data)[index];
    }
    void storeByte(jint index, jint value) const {
        if (kind == 'Z') static_cast<jboolean*>(data)[index] = static_cast<jboolean>(value & 1);
        else static_cast<jbyte*>(data)[index] = narrow<jbyte>(value);
    }
};
// One JNI acquisition per distinct input array. Duplicate parameters share the same buffer.
// This uses ordinary array elements, so exceptional paths may safely call JNI.
template<size_t N> class ArrayScope {
    JNIEnv* env;
    std::array<ArrayView, N> entries{};
    size_t size = 0;
public:
    explicit ArrayScope(JNIEnv* e) : env(e) {}
    ArrayScope(const ArrayScope&) = delete;
    ~ArrayScope() {
        for (size_t i = 0; i < size; i++) {
            auto& v = entries[i];
            if (!v.data) continue;
            switch (v.kind) {
#define RELEASE(C, K, T) case C: env->Release##K##ArrayElements(static_cast<T##Array>(v.object), static_cast<T*>(v.data), 0); break;
                RELEASE('Z', Boolean, jboolean)
                RELEASE('B', Byte, jbyte)
                RELEASE('C', Char, jchar)
                RELEASE('S', Short, jshort)
                RELEASE('I', Int, jint)
                RELEASE('J', Long, jlong)
                RELEASE('F', Float, jfloat)
                RELEASE('D', Double, jdouble)
#undef RELEASE
            }
        }
    }
    ArrayView acquire(jarray object, char kind) {
        if (!object) return {};
        for (size_t i = 0; i < size; i++) if (env->IsSameObject(object, entries[i].object)) return entries[i];
        ArrayView v{object, nullptr, env->GetArrayLength(object), kind};
        switch (kind) {
#define ACQUIRE(C, K, T) case C: v.data = env->Get##K##ArrayElements(static_cast<T##Array>(object), nullptr); break;
            ACQUIRE('Z', Boolean, jboolean)
            ACQUIRE('B', Byte, jbyte)
            ACQUIRE('C', Char, jchar)
            ACQUIRE('S', Short, jshort)
            ACQUIRE('I', Int, jint)
            ACQUIRE('J', Long, jlong)
            ACQUIRE('F', Float, jfloat)
            ACQUIRE('D', Double, jdouble)
#undef ACQUIRE
        }
        entries[size++] = v;
        return v;
    }
};

}
