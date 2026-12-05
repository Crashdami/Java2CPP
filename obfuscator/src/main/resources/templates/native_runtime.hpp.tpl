#pragma once
#include <jni.h>
#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <new>
#include <vector>

namespace j2cpp::runtime {
struct ReferencePool;
struct ReferenceCell {
    jobject value;
    ReferencePool* pool;
    size_t count;
    ReferenceCell* next;
};
inline thread_local ReferencePool* currentReferences = nullptr;
struct ReferencePool {
    JNIEnv* env;
    ReferenceCell* cells;
    size_t capacity;
    size_t used = 0;
    ReferenceCell* free = nullptr;
    ReferencePool* previous;
    void activate(JNIEnv* e, ReferenceCell* storage, size_t count) {
        env = e; cells = storage; capacity = count;
        previous = currentReferences; currentReferences = this;
    }
    ReferenceCell* acquire(jobject object) {
        ReferenceCell* cell;
        if (free) { cell = free; free = free->next; }
        else {
            if (used == capacity) throw std::bad_alloc();
            cell = &cells[used++];
        }
        cell->value = object; cell->pool = this; cell->count = 1; cell->next = nullptr;
        return cell;
    }
    void release(ReferenceCell* cell) {
        if (--cell->count != 0) return;
        env->DeleteLocalRef(cell->value);
        cell->value = nullptr; cell->next = free; free = cell;
    }
};
// At most one owner per live local/stack value, plus bounded instruction temporaries.
// Reserving before the body avoids C++ allocation failures inside Java monitor regions.
template<size_t N> class RefArena {
    std::array<ReferenceCell, (N <= 64 ? N : 0)> local;
    std::unique_ptr<ReferenceCell[]> heap;
    ReferencePool pool;
public:
    explicit RefArena(JNIEnv* env) {
        if constexpr (N > 64) heap.reset(new ReferenceCell[N]);
        pool.activate(env, N <= 64 ? local.data() : heap.get(), N);
    }
    ~RefArena() { currentReferences = pool.previous; }
    RefArena(const RefArena&) = delete;
};
struct Ref {
    jobject object = nullptr;
    ReferenceCell* cell = nullptr;
    Ref() = default;
    Ref(const Ref& other) : object(other.object), cell(other.cell) { if (cell) ++cell->count; }
    Ref(Ref&& other) noexcept : object(other.object), cell(other.cell) { other.object = nullptr; other.cell = nullptr; }
    ~Ref() { if (cell) cell->pool->release(cell); }
    Ref& operator=(const Ref& other) {
        if (this == &other) return *this;
        if (other.cell) ++other.cell->count;
        if (cell) cell->pool->release(cell);
        object = other.object; cell = other.cell;
        return *this;
    }
    Ref& operator=(Ref&& other) noexcept {
        if (this == &other) return *this;
        if (cell) cell->pool->release(cell);
        object = other.object; cell = other.cell;
        other.object = nullptr; other.cell = nullptr;
        return *this;
    }
    static Ref borrow(jobject value) { Ref ref; ref.object = value; return ref; }
    static Ref adopt(JNIEnv*, jobject value) {
        Ref ref;
        if (value) {
            if (!currentReferences) throw std::bad_alloc();
            ref.cell = currentReferences->acquire(value);
        }
        ref.object = value;
        return ref;
    }
};
struct ClassContext {
    jweak owner = nullptr;
    std::vector<jmethodID> bridges;
    std::unique_ptr<std::atomic<jfieldID>[]> fields;
    std::unique_ptr<std::atomic<jmethodID>[]> constructors;
};
// Resolve lazily: registration must not eagerly load a mod's dependent classes.
inline jfieldID resolveField(JNIEnv* env, jclass clazz, ClassContext* context, size_t index) {
    jfieldID field = context->fields[index].load(std::memory_order_acquire);
    if (field) return field;
    auto member = Ref::adopt(env, env->CallStaticObjectMethodA(clazz, context->bridges[index], nullptr));
    if (env->ExceptionCheck()) return nullptr;
    field = env->FromReflectedField(member.object);
    if (field) context->fields[index].store(field, std::memory_order_release);
    return field;
}
inline jmethodID resolveConstructor(JNIEnv* env, jclass clazz, jclass target, ClassContext* context, size_t index) {
    jmethodID method = context->constructors[index].load(std::memory_order_acquire);
    if (method) return method;
    auto descriptor = Ref::adopt(env, env->CallStaticObjectMethodA(clazz, context->bridges[index], nullptr));
    if (env->ExceptionCheck()) return nullptr;
    const char* text = env->GetStringUTFChars(static_cast<jstring>(descriptor.object), nullptr);
    if (!text) return nullptr;
    method = env->GetMethodID(target, "<init>", text);
    env->ReleaseStringUTFChars(static_cast<jstring>(descriptor.object), text);
    if (method) context->constructors[index].store(method, std::memory_order_release);
    return method;
}
inline std::mutex contextsMutex;
inline std::vector<std::unique_ptr<ClassContext>> contexts;

inline jlong retainContext(JNIEnv* env, jclass clazz, std::unique_ptr<ClassContext> context) {
    context->owner = env->NewWeakGlobalRef(clazz);
    if (!context->owner) return 0;
    jweak owner = context->owner;
    try {
        std::lock_guard<std::mutex> lock(contextsMutex);
        for (auto it = contexts.begin(); it != contexts.end();) {
            if (env->IsSameObject((*it)->owner, nullptr)) {
                env->DeleteWeakGlobalRef((*it)->owner);
                it = contexts.erase(it);
            } else ++it;
        }
        auto* pointer = context.get();
        contexts.push_back(std::move(context));
        return static_cast<jlong>(reinterpret_cast<intptr_t>(pointer));
    } catch (...) {
        env->DeleteWeakGlobalRef(owner);
        throw;
    }
}
inline void releaseContexts(JNIEnv* env) {
    std::lock_guard<std::mutex> lock(contextsMutex);
    for (auto& context : contexts) env->DeleteWeakGlobalRef(context->owner);
    contexts.clear();
}
}
