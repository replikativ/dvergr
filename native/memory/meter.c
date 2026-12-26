/* Estimates how many bytes of the Java heap each owner keeps.

   The JVM reports about one allocation in every INTERVAL bytes. Each sample is
   weighted by how likely it was, charged to the owner of the allocating thread,
   and tagged with owner and weight. When the collector frees the object, the tag
   comes back and the charge is taken off. This works for virtual threads, whose
   allocation Java itself does not count.

   Owner 0 is nobody. No libc is needed. Build with build.sh. */
#include <jvmti.h>
#include <stdatomic.h>
#include <stdint.h>

#define INTERVAL 65536
#define OWNERS 65536 /* the low 16 bits of a tag; the rest is the weight in 16 bytes */
#define API __attribute__((visibility("default")))

API const char meter_source[] = SOURCE;
API _Atomic int64_t meter_live[OWNERS];    /* estimated bytes not yet freed */
API _Atomic int64_t meter_total[OWNERS];   /* estimated bytes ever allocated */
API _Atomic int64_t meter_samples[OWNERS]; /* samples not yet freed */

static JavaVM *vm;
static jvmtiEnv *ti;

/* size / (1 - e^-x) for x = size / INTERVAL: a small object stands for many like it */
static int64_t weight(int64_t size) {
  double x = (double)size / INTERVAL, term = 1, e = 1;
  if (x > 32) return size;
  int halvings = 0;
  while (x > 0.5) { x /= 2; halvings++; }
  for (int i = 1; i < 12; i++) { term *= -x / i; e += term; }
  while (halvings--) e *= e;
  return (int64_t)(size / (1 - e));
}

static void JNICALL sampled(jvmtiEnv *env, JNIEnv *jni, jthread thread, jobject object, jclass type, jlong size) {
  void *local = 0;
  if ((*env)->GetThreadLocalStorage(env, thread, &local) != JVMTI_ERROR_NONE) return;
  int64_t owner = (int64_t)(intptr_t)local;
  if (owner <= 0 || owner >= OWNERS) return;
  int64_t units = weight(size) / 16;
  if ((*env)->SetTag(env, object, units * OWNERS + owner) != JVMTI_ERROR_NONE) return;
  atomic_fetch_add_explicit(&meter_live[owner], units * 16, memory_order_relaxed);
  atomic_fetch_add_explicit(&meter_total[owner], units * 16, memory_order_relaxed);
  atomic_fetch_add_explicit(&meter_samples[owner], 1, memory_order_relaxed);
}

static void JNICALL freed(jvmtiEnv *env, jlong tag) {
  int64_t owner = tag % OWNERS;
  atomic_fetch_sub_explicit(&meter_live[owner], tag / OWNERS * 16, memory_order_relaxed);
  atomic_fetch_sub_explicit(&meter_samples[owner], 1, memory_order_relaxed);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *jvm, void *reserved) { vm = jvm; return JNI_VERSION_21; }

/* 0, or the JVMTI error that prevents metering (another agent may hold the sampler). */
API int meter_start(void) {
  if (ti) return 0;
  jvmtiEnv *env = 0;
  if ((*vm)->GetEnv(vm, (void **)&env, JVMTI_VERSION_21) != JNI_OK) return -1;
  jvmtiCapabilities c = {0};
  c.can_tag_objects = c.can_generate_object_free_events = 1;
  c.can_generate_sampled_object_alloc_events = c.can_support_virtual_threads = 1;
  jvmtiEventCallbacks callbacks = {0};
  callbacks.SampledObjectAlloc = sampled;
  callbacks.ObjectFree = freed;
  int e;
  if ((e = (*env)->AddCapabilities(env, &c)) || (e = (*env)->SetHeapSamplingInterval(env, INTERVAL)) ||
      (e = (*env)->SetEventCallbacks(env, &callbacks, sizeof callbacks)) ||
      (e = (*env)->SetEventNotificationMode(env, JVMTI_ENABLE, JVMTI_EVENT_OBJECT_FREE, 0)) ||
      (e = (*env)->SetEventNotificationMode(env, JVMTI_ENABLE, JVMTI_EVENT_SAMPLED_OBJECT_ALLOC, 0))) {
    (*env)->DisposeEnvironment(env);
    return e;
  }
  ti = env;
  return 0;
}

/* Charge what the calling thread allocates to `owner` from now on. */
API int meter_charge(int owner) { return (*ti)->SetThreadLocalStorage(ti, 0, (void *)(intptr_t)owner); }

/* Count at once what collections so far have freed. Otherwise a thread of the JVM does it soon after.
   Enabling the event again changes nothing, but the JVM first reports to us what is not reported yet. */
API int meter_flush(void) {
  return (*ti)->SetEventNotificationMode(ti, JVMTI_ENABLE, JVMTI_EVENT_OBJECT_FREE, 0);
}
