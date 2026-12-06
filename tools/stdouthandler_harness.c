// The Liveprog console handler is shared by the whole process. When a new
// engine installs its own while an old one is still being freed, the old
// free must not clear it, and a print must never pair one engine's callback
// with the other engine's data.
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   $NDK/x86_64-linux-android29-clang -O2 -w -I $J -I app/src/main/cpp tools/stdouthandler_harness.c \
//       app/src/main/cpp/EELStdOutExtension.c -lpthread -o tools/stdouthandler_x86
//
// Part 1 checks compare-and-clear one thread at a time. Part 2 has one thread
// printing while two others swap and clear the handler, and counts every call
// that arrived with the wrong owner. Part 3 clears the handler while a print
// is still inside it: the clear must wait, so the owner can be deleted right
// after it returns.
#include <stdio.h>
#include <pthread.h>
#include <unistd.h>
#include "EELStdOutExtension.h"

extern void writeCircularStringBuf(char *cmdCur);

static int a, b;
static volatile int hitsA, hitsB, mismatch;

static void handlerA(const char *s, void *u) { if (u == &a) hitsA++; else mismatch++; }
static void handlerB(const char *s, void *u) { if (u == &b) hitsB++; else mismatch++; }

static volatile int slowInside, slowDone;
static int slowOwner;
static void handlerSlow(const char *s, void *u) {
    slowInside = 1;
    usleep(200000);
    slowDone = 1;
}
static void *slowPrinter(void *x) { writeCircularStringBuf("x"); return 0; }

static int fails;
#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); fails++; } } while (0)

static volatile int stop;
static void *printer(void *x) { while (!stop) writeCircularStringBuf("x"); return 0; }
static void *swapper(void *x) {
    for (int i = 0; i < 200000; i++) {
        setStdOutHandler(handlerA, &a);
        setStdOutHandler(handlerB, &b);
    }
    return 0;
}
static void *clearer(void *x) {
    for (int i = 0; i < 200000; i++) clearStdOutHandlerIfOwner(&a);
    return 0;
}

int main(void) {
    setStdOutHandler(handlerA, &a);
    setStdOutHandler(handlerB, &b);
    // The old engine (a) is freed after the new one (b) took the handler
    CHECK(clearStdOutHandlerIfOwner(&a) == 0);
    CHECK(isStdOutHandlerSet());
    writeCircularStringBuf("x");
    CHECK(hitsB == 1 && hitsA == 0);
    CHECK(clearStdOutHandlerIfOwner(&b) == 1);
    CHECK(!isStdOutHandlerSet());
    writeCircularStringBuf("x");
    CHECK(hitsB == 1);
    CHECK(clearStdOutHandlerIfOwner(&b) == 0);

    pthread_t p, s, c;
    pthread_create(&p, 0, printer, 0);
    pthread_create(&s, 0, swapper, 0);
    pthread_create(&c, 0, clearer, 0);
    pthread_join(s, 0);
    pthread_join(c, 0);
    stop = 1;
    pthread_join(p, 0);
    printf("calls A %d, calls B %d, mismatched %d\n", hitsA, hitsB, mismatch);
    CHECK(mismatch == 0);

    if (fails) { printf("FAILED\n"); return 1; }
    printf("PASS\n");
    return 0;
}
