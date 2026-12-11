// SPDX-License-Identifier: GPL-3.0-or-later

// IpaBox Android panel display link (dev.ipabox.app.DisplayLink): receives zero-copy
// AHardwareBuffers from gpu-host and presents them on an ASurfaceControl child layer with
// Android 12+ frame-rate locking.
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "display_link.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "IpaBox", __VA_ARGS__)

enum { kBuffers = 16 };
struct Buffer {
  uint64_t id;
  AHardwareBuffer* buffer;
  uint32_t width, height;
};

struct Layer {
  ASurfaceControl* control;
  int holds;
};

static void layer_drop(struct Layer* layer) {
  if (--layer->holds) return;
  ASurfaceControl_release(layer->control);
  free(layer);
}

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_client_lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow* g_window;
static struct Layer* g_layer;
static int g_left, g_top, g_width, g_height;
static int g_shown = 1;
static float g_alpha = 0;
static int64_t g_frames;
static int g_client = -1;
static uint32_t g_generation;
static int g_on_screen;
static uint32_t g_on_screen_seq;
static uint32_t g_frame_width, g_frame_height;
static int g_size_changed;
static struct Buffer g_buffers[kBuffers];
static int g_started;
static float g_rate;
static float g_rate_set;
static int g_rate_active;

static JavaVM* g_vm;
static jclass g_display_link;
static jmethodID g_on_frame_size;

// Android ADPF (API 33+ / 35+): resolved dynamically so this library stays compatible with older APIs.
typedef struct APerformanceHintManager APerformanceHintManager;
typedef struct APerformanceHintSession APerformanceHintSession;
static APerformanceHintManager* (*g_hint_mgr)(void);
static APerformanceHintSession* (*g_hint_create)(APerformanceHintManager*, const int32_t*, size_t, int64_t);
static int (*g_hint_update_target)(APerformanceHintSession*, int64_t);
static int (*g_hint_report_work)(APerformanceHintSession*, int64_t);
static int (*g_hint_notify_inc)(APerformanceHintSession*, int, int, const char*);
static APerformanceHintSession* g_hint_session;
static int64_t g_hint_target_ns = 8333333LL;  // 120 Hz default until iOS reports its rate
static int64_t g_last_boost_ns;
static int64_t g_last_frame_ns;

enum { kIdleVrrMs = 1000 };

static int64_t mono_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void hint_init_for_tid(int32_t tid) {  // g_lock held
  static int looked;
  if (!looked) {
    looked = 1;
    g_hint_mgr = (APerformanceHintManager* (*)(void))dlsym(RTLD_DEFAULT, "APerformanceHint_getManager");
    g_hint_create = (APerformanceHintSession* (*)(APerformanceHintManager*, const int32_t*, size_t, int64_t))
        dlsym(RTLD_DEFAULT, "APerformanceHint_createSession");
    g_hint_update_target = (int (*)(APerformanceHintSession*, int64_t))
        dlsym(RTLD_DEFAULT, "APerformanceHint_updateTargetWorkDuration");
    g_hint_report_work = (int (*)(APerformanceHintSession*, int64_t))
        dlsym(RTLD_DEFAULT, "APerformanceHint_reportActualWorkDuration");
    g_hint_notify_inc = (int (*)(APerformanceHintSession*, int, int, const char*))
        dlsym(RTLD_DEFAULT, "APerformanceHint_notifyWorkloadIncrease");
  }
  if (!g_hint_mgr || !g_hint_create || g_hint_session) return;
  APerformanceHintManager* mgr = g_hint_mgr();
  if (!mgr) return;
  int64_t target = g_rate > 10.0f ? (int64_t)(1000000000.0 / g_rate) : g_hint_target_ns;
  g_hint_target_ns = target;
  g_hint_session = g_hint_create(mgr, &tid, 1, target);
  if (g_hint_session) LOGI("display link: ADPF hint session active (target %lld ns)", (long long)target);
}

static APerformanceHintSession* hint_take_burst(int64_t now) {  // g_lock held
  if (!g_hint_session || !g_hint_notify_inc) return NULL;
  if (now - g_last_boost_ns < 80000000LL) return NULL;
  g_last_boost_ns = now;
  return g_hint_session;
}

static void set_rate(ASurfaceTransaction* t) {
  static void (*set_strategy)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t);
  static void (*set_compat)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t);
  static int looked;
  if (!looked) {
    looked = 1;
    set_strategy = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t))
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
    set_compat = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t))
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRate");
  }
  float target = (g_rate_active && g_shown) ? g_rate : 0.0f;
  if (!g_layer || target == g_rate_set) return;
  if (set_strategy) {
    set_strategy(t, g_layer->control, target, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */,
                 1 /* ANATIVEWINDOW_CHANGE_FRAME_RATE_ALWAYS */);
    g_rate_set = target;
  } else if (set_compat) {
    set_compat(t, g_layer->control, target, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */);
    g_rate_set = target;
  }
}

static int send_released(int fd, uint32_t seq, int fence) {
  struct DisplayPacket p = {kDisplayReleased, seq, fence >= 0 ? kDisplayReleaseFence : 0, 0, 0};
  struct iovec iov = {&p, sizeof p};
  struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1};
  _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {0};
  if (fence >= 0) {
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    struct cmsghdr* c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &fence, sizeof fence);
  }
  ssize_t sent;
  do sent = sendmsg(fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
  while (sent < 0 && errno == EINTR);
  if (sent < 0) return errno;
  return sent == (ssize_t)sizeof p ? 0 : EIO;
}

typedef void (*BufferReleaseCallback)(void* context, int release_fence_fd);
typedef void (*SetBufferWithRelease)(ASurfaceTransaction*, ASurfaceControl*, AHardwareBuffer*, int,
                                     void*, BufferReleaseCallback);

static SetBufferWithRelease buffer_release_api(void) {  // g_lock held
  static SetBufferWithRelease set;
  static int looked;
  if (!looked) {
    looked = 1;
    set = (SetBufferWithRelease)dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setBufferWithRelease");
  }
  return set;
}

static void send_showing(void) {  // g_lock held
  if (g_client < 0) return;
  struct DisplayPacket p = {kDisplayShowing, g_layer != NULL, buffer_release_api() != NULL, kDisplayVersion, 0};
  ssize_t sent;
  do sent = send(g_client, &p, sizeof p, MSG_NOSIGNAL | MSG_DONTWAIT);
  while (sent < 0 && errno == EINTR);
  if (sent != (ssize_t)sizeof p) shutdown(g_client, SHUT_RDWR);
}

struct FrameRelease {
  uint32_t generation, seq;
  int forward_fence;
  int fence;
};

static int acknowledge(const struct FrameRelease* frame, int fence) {
  int error = 0;
  pthread_mutex_lock(&g_client_lock);
  if (frame->generation == g_generation && g_client >= 0) {
    error = send_released(g_client, frame->seq, fence);
    if (error && error != EAGAIN && !(fence >= 0 && error == ETOOMANYREFS))
      shutdown(g_client, SHUT_RDWR);
  }
  pthread_mutex_unlock(&g_client_lock);
  return error;
}

static void abort_release(const struct FrameRelease* frame) {
  pthread_mutex_lock(&g_client_lock);
  if (frame->generation == g_generation && g_client >= 0) shutdown(g_client, SHUT_RDWR);
  pthread_mutex_unlock(&g_client_lock);
}

static void free_release(struct FrameRelease* frame) {
  if (frame->fence >= 0) close(frame->fence);
  free(frame);
}

static void* release_after_fence(void* context) {
  struct FrameRelease* frame = context;
  int fd = -1;
  pthread_mutex_lock(&g_client_lock);
  if (frame->generation == g_generation && g_client >= 0) {
    fd = fcntl(g_client, F_DUPFD_CLOEXEC, 0);
    if (fd < 0) shutdown(g_client, SHUT_RDWR);
  }
  pthread_mutex_unlock(&g_client_lock);
  if (fd >= 0) {
    const short closed = POLLRDHUP | POLLHUP | POLLERR | POLLNVAL;
    struct pollfd p[] = {{fd, POLLRDHUP, 0}, {frame->fence, POLLIN, 0}};
    if (frame->fence < 0) p[0].events |= POLLOUT;
    for (;;) {
      int ready;
      do ready = poll(p, 2, -1);
      while (ready < 0 && errno == EINTR);
      if (p[0].revents & closed) break;
      if (ready < 0 || (p[1].revents & (POLLERR | POLLHUP | POLLNVAL))) {
        abort_release(frame);
        break;
      }
      if (!(p[1].revents & POLLIN) && !(p[0].revents & POLLOUT)) continue;
      if (acknowledge(frame, -1) != EAGAIN) break;
      p[1].fd = -1;
      p[0].events |= POLLOUT;
    }
    close(fd);
  }
  free_release(frame);
  return NULL;
}

static void on_buffer_release(void* context, int fence) {
  struct FrameRelease* frame = context;
  if (!frame) {
    if (fence >= 0) close(fence);
    return;
  }
  frame->fence = fence;
  if (fence < 0 || frame->forward_fence) {
    int error = acknowledge(frame, fence);
    if (error != EAGAIN && !(fence >= 0 && error == ETOOMANYREFS)) {
      free_release(frame);
      return;
    }
  }
  pthread_t worker;
  if (pthread_create(&worker, NULL, release_after_fence, frame) == 0) {
    pthread_detach(worker);
    return;
  }
  abort_release(frame);
  free_release(frame);
}

static void release_frame(uint32_t generation, uint32_t seq, int fence, int forward) {
  struct FrameRelease* frame = malloc(sizeof *frame);
  if (!frame) {
    const struct FrameRelease failed = {.generation = generation};
    abort_release(&failed);
    if (fence >= 0) close(fence);
    return;
  }
  *frame = (struct FrameRelease){.generation = generation, .seq = seq, .forward_fence = forward, .fence = -1};
  on_buffer_release(frame, fence);
}

struct Shown {
  uint32_t generation;
  uint32_t replaced_seq;
  int replaced;
  struct Layer* layer;
};

static void on_complete(void* context, ASurfaceTransactionStats* stats) {
  struct Shown* shown = context;
  if (shown->replaced) {
    int fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, shown->layer->control);
    release_frame(shown->generation, shown->replaced_seq, fence, 0);
  }
  pthread_mutex_lock(&g_lock);
  layer_drop(shown->layer);
  pthread_mutex_unlock(&g_lock);
  free(shown);
}

static void set_shown(ASurfaceTransaction* t) {
  int visible = g_shown && g_on_screen && g_alpha > 0;
  ASurfaceTransaction_setVisibility(t, g_layer->control,
                                    visible ? ASURFACE_TRANSACTION_VISIBILITY_SHOW : ASURFACE_TRANSACTION_VISIBILITY_HIDE);
  if (visible) ASurfaceTransaction_setBufferAlpha(t, g_layer->control, g_alpha);
}

static void apply(AHardwareBuffer* buffer, uint32_t width, uint32_t height, int fence, uint32_t seq,
                  uint32_t flags) {
  if (!g_layer) return;
  ASurfaceTransaction* t = ASurfaceTransaction_create();
  if (buffer) {
    SetBufferWithRelease set = buffer_release_api();
    if (set) {
      struct FrameRelease* frame = malloc(sizeof *frame);
      *frame = (struct FrameRelease){.generation = g_generation, .seq = seq,
                                     .forward_fence = (flags & kDisplayReleaseFences) != 0,
                                     .fence = -1};
      set(t, g_layer->control, buffer, fence, frame, on_buffer_release);
    } else {
      ASurfaceTransaction_setBuffer(t, g_layer->control, buffer, fence);
      struct Shown* shown = calloc(1, sizeof *shown);
      shown->generation = g_generation;
      shown->replaced = g_on_screen;
      shown->replaced_seq = g_on_screen_seq;
      shown->layer = g_layer;
      ++g_layer->holds;
      ASurfaceTransaction_setOnComplete(t, shown, on_complete);
    }
    ASurfaceTransaction_setBufferTransparency(t, g_layer->control, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ARect source = {0, 0, (int32_t)width, (int32_t)height};
    ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
    if (g_width > 0 && g_height > 0)
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    g_on_screen = 1;
    g_on_screen_seq = seq;
    if (width != g_frame_width || height != g_frame_height) g_size_changed = 1;
    g_frame_width = width, g_frame_height = height;
    g_rate_active = 1;
  }
  set_shown(t);
  ASurfaceTransaction_setZOrder(t, g_layer->control, 1);
  set_rate(t);
  ASurfaceTransaction_apply(t);
  ASurfaceTransaction_delete(t);
}

static void forget_buffers(void) {
  for (int i = 0; i < kBuffers; ++i) {
    if (g_buffers[i].buffer) AHardwareBuffer_release(g_buffers[i].buffer);
    g_buffers[i].buffer = NULL;
  }
}

static void tell_frame_size(void) {
  JNIEnv* env = NULL;
  if (!g_vm || !g_display_link || !g_on_frame_size) return;
  if ((*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) {
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return;
    (*env)->CallStaticVoidMethod(env, g_display_link, g_on_frame_size);
    (*g_vm)->DetachCurrentThread(g_vm);
    return;
  }
  (*env)->CallStaticVoidMethod(env, g_display_link, g_on_frame_size);
}

static void serve(int fd) {
  pthread_mutex_lock(&g_lock);
  pthread_mutex_lock(&g_client_lock);
  g_client = fd;
  ++g_generation;
  pthread_mutex_unlock(&g_client_lock);
  g_on_screen = 0;
  send_showing();
  pthread_mutex_unlock(&g_lock);
  LOGI("display link: the host is here");
  for (;;) {
    pthread_mutex_lock(&g_lock);
    int watch_idle = g_rate_active && g_shown && g_rate > 0.0f && g_layer != NULL;
    pthread_mutex_unlock(&g_lock);
    if (watch_idle) {
      struct pollfd pfd = {fd, POLLIN, 0};
      int pr = poll(&pfd, 1, kIdleVrrMs);
      if (pr < 0 && errno == EINTR) continue;
      if (pr == 0) {
        pthread_mutex_lock(&g_lock);
        if (g_rate_active) {
          g_rate_active = 0;
          if (g_layer && g_rate_set != 0.0f) {
            ASurfaceTransaction* t = ASurfaceTransaction_create();
            set_rate(t);
            ASurfaceTransaction_apply(t);
            ASurfaceTransaction_delete(t);
          }
        }
        pthread_mutex_unlock(&g_lock);
        continue;
      }
    }
    struct DisplayPacket p;
    _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int) * 4)];
    struct iovec iov = {&p, sizeof p};
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    ssize_t n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) break;
    int fence = -1;
    size_t descriptors = 0;
    for (struct cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
      int count = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
      descriptors += count;
      for (int i = 0; i < count; ++i) {
        int got;
        memcpy(&got, CMSG_DATA(c) + i * sizeof(int), sizeof got);
        if (fence < 0) fence = got; else close(got);
      }
    }
    if (n != (ssize_t)sizeof p || (msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) {
      if (fence >= 0) close(fence);
      break;
    }
    uint64_t id = (uint64_t)p.b << 32 | p.a;
    if (p.magic == kDisplayBuffer) {
      if (fence >= 0) close(fence);
      AHardwareBuffer* buffer = NULL;
      if (AHardwareBuffer_recvHandleFromUnixSocket(fd, &buffer) != 0 || !buffer) break;
      pthread_mutex_lock(&g_lock);
      int slot = -1;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) slot = i;
      for (int i = 0; slot < 0 && i < kBuffers; ++i)
        if (!g_buffers[i].buffer) slot = i;
      if (slot < 0) slot = (int)(id % kBuffers);
      if (g_buffers[slot].buffer && g_buffers[slot].id == id) {
        // Keep the held handle when the host resends an already-known buffer id so SurfaceFlinger's
        // layer buffer cache does not lose the id ("invalid buffer id").
        AHardwareBuffer_release(buffer);
        g_buffers[slot].width = p.c, g_buffers[slot].height = p.d;
      } else {
        if (g_buffers[slot].buffer) AHardwareBuffer_release(g_buffers[slot].buffer);
        g_buffers[slot] = (struct Buffer){id, buffer, p.c, p.d};
      }
      pthread_mutex_unlock(&g_lock);
    } else if (p.magic == kDisplayFrame) {
      if (descriptors != ((p.d & kDisplayAcquireFence) != 0)) {
        if (fence >= 0) close(fence);
        break;
      }
      int64_t t0 = mono_ns();
      pthread_mutex_lock(&g_lock);
      APerformanceHintSession* burst_session = NULL;
      if (g_last_frame_ns > 0 && t0 - g_last_frame_ns > 50000000LL) {
        burst_session = hint_take_burst(t0);
      }
      g_last_frame_ns = t0;
      APerformanceHintSession* report_session = g_hint_session;
      struct Buffer* b = NULL;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) b = &g_buffers[i];
      if (b && g_layer) {
        int resized = 0;
        ++g_frames;
        apply(b->buffer, b->width, b->height, fence, p.c, p.d);
        resized = g_size_changed;
        g_size_changed = 0;
        pthread_mutex_unlock(&g_lock);
        if (burst_session && g_hint_notify_inc) g_hint_notify_inc(burst_session, 1, 1, "ipabox-frame");
        if (report_session && g_hint_report_work) {
          int64_t dt = mono_ns() - t0;
          if (dt > 0) g_hint_report_work(report_session, dt);
        }
        if (resized) tell_frame_size();
      } else {
        uint32_t generation = g_generation;
        pthread_mutex_unlock(&g_lock);
        if (burst_session && g_hint_notify_inc) g_hint_notify_inc(burst_session, 1, 1, "ipabox-frame");
        if (report_session && g_hint_report_work) {
          int64_t dt = mono_ns() - t0;
          if (dt > 0) g_hint_report_work(report_session, dt);
        }
        release_frame(generation, p.c, fence, (p.d & kDisplayReleaseFences) != 0);
      }
    } else {
      if (fence >= 0) close(fence);
      break;
    }
  }
  pthread_mutex_lock(&g_lock);
  pthread_mutex_lock(&g_client_lock);
  g_client = -1;
  ++g_generation;
  shutdown(fd, SHUT_RDWR);
  pthread_mutex_unlock(&g_client_lock);
  if (g_layer && g_on_screen) {
    SetBufferWithRelease set = buffer_release_api();
    if (set) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      set(t, g_layer->control, NULL, -1, NULL, on_buffer_release);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
  }
  g_on_screen = 0;
  g_rate_active = 0;
  g_size_changed = 1;
  forget_buffers();
  apply(NULL, 0, 0, -1, 0, 0);
  pthread_mutex_unlock(&g_lock);
  close(fd);
  LOGI("display link: the host is gone");
}

static void* listen_main(void* arg) {
  (void)arg;
  setpriority(PRIO_PROCESS, 0, -8);
  pthread_mutex_lock(&g_lock);
  hint_init_for_tid((int32_t)syscall(SYS_gettid));
  pthread_mutex_unlock(&g_lock);
  struct sockaddr_un sa = {0};
  sa.sun_family = AF_UNIX;
  const size_t n = strlen(IPABOX_DISPLAY_LINK_NAME);
  memcpy(sa.sun_path + 1, IPABOX_DISPLAY_LINK_NAME, n);
  int ls = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (ls < 0 || bind(ls, (struct sockaddr*)&sa, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) != 0 ||
      listen(ls, 1) != 0) {
    LOGI("display link: cannot listen: %s", strerror(errno));
    if (ls >= 0) close(ls);
    return NULL;
  }
  for (;;) {
    int fd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) {
      if (errno == EINTR) continue;
      break;
    }
    serve(fd);
  }
  close(ls);
  return NULL;
}

JNIEXPORT void JNICALL Java_dev_ipabox_app_DisplayLink_setSurface(JNIEnv* env, jclass cls, jobject surface) {
  if (g_vm == NULL) (*env)->GetJavaVM(env, &g_vm);
  if (g_display_link == NULL) g_display_link = (jclass)(*env)->NewGlobalRef(env, cls);
  if (g_on_frame_size == NULL) {
    g_on_frame_size = (*env)->GetStaticMethodID(env, cls, "onFrameSize", "()V");
    if (g_on_frame_size == NULL) (*env)->ExceptionClear(env);
  }
  pthread_mutex_lock(&g_lock);
  if (g_layer) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    SetBufferWithRelease set = buffer_release_api();
    if (set && g_on_screen) set(t, g_layer->control, NULL, -1, NULL, on_buffer_release);
    ASurfaceTransaction_reparent(t, g_layer->control, NULL);
    if (!set && g_on_screen && g_client >= 0) {
      struct Shown* shown = malloc(sizeof *shown);
      *shown = (struct Shown){g_generation, g_on_screen_seq, 1, g_layer};
      ++g_layer->holds;
      ASurfaceTransaction_setOnComplete(t, shown, on_complete);
    }
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
    layer_drop(g_layer);
  }
  if (g_window) ANativeWindow_release(g_window);
  g_layer = NULL;
  g_window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
  ASurfaceControl* control = g_window ? ASurfaceControl_createFromWindow(g_window, "IpaBox container") : NULL;
  if (control) {
    g_layer = calloc(1, sizeof *g_layer);
    g_layer->control = control;
    g_layer->holds = 1;
  }
  g_rate_active = 0;
  g_rate_set = 0;
  g_on_screen = 0;
  send_showing();
  if (!g_started) {
    g_started = 1;
    pthread_t t;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_create(&t, &attr, listen_main, NULL);
    pthread_attr_destroy(&attr);
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_ipabox_app_DisplayLink_setFrameRate(JNIEnv* env, jclass cls, jfloat hz) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_rate = hz;
  APerformanceHintSession* update_session = NULL;
  int64_t update_target = 0;
  if (hz > 10.0f) {
    g_hint_target_ns = (int64_t)(1000000000.0 / hz);
    update_session = g_hint_session;
    update_target = g_hint_target_ns;
  }
  float target = (g_rate_active && g_shown) ? g_rate : 0.0f;
  if (g_layer && target != g_rate_set) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    set_rate(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
  if (update_session && g_hint_update_target) {
    g_hint_update_target(update_session, update_target);
  }
}

JNIEXPORT void JNICALL Java_dev_ipabox_app_DisplayLink_setPanel(JNIEnv* env, jclass cls, jint left, jint top,
                                                                 jint width, jint height, jboolean on) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_left = left, g_top = top, g_width = width, g_height = height;
  g_shown = on;
  if (g_layer) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    if (g_on_screen && g_width > 0 && g_height > 0) {
      ARect source = {0, 0, (int32_t)g_frame_width, (int32_t)g_frame_height};
      ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    }
    set_shown(t);
    set_rate(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL Java_dev_ipabox_app_DisplayLink_setAlpha(JNIEnv* env, jclass cls, jfloat alpha) {
  (void)env;
  (void)cls;
  if (alpha < 0) alpha = 0;
  if (alpha > 1) alpha = 1;
  pthread_mutex_lock(&g_lock);
  if (alpha != g_alpha) {
    g_alpha = alpha;
    if (g_layer) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      set_shown(t);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
  }
  pthread_mutex_unlock(&g_lock);
}

JNIEXPORT jlong JNICALL Java_dev_ipabox_app_DisplayLink_frameCount(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  int64_t n = g_frames;
  pthread_mutex_unlock(&g_lock);
  return n;
}

JNIEXPORT jlong JNICALL Java_dev_ipabox_app_DisplayLink_frameSizeNative(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  jlong size = ((jlong)(uint32_t)g_frame_width << 32) | (jlong)(uint32_t)g_frame_height;
  pthread_mutex_unlock(&g_lock);
  return size;
}

JNIEXPORT void JNICALL Java_dev_ipabox_app_DisplayLink_hintBoost(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  int64_t now = mono_ns();
  pthread_mutex_lock(&g_lock);
  APerformanceHintSession* session = hint_take_burst(now);
  pthread_mutex_unlock(&g_lock);
  if (session && g_hint_notify_inc) {
    g_hint_notify_inc(session, 1, 1, "ipabox-touch");
  }
}
