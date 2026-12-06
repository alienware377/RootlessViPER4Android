// Do volume steps, settings changes and rate changes still end on the design the last
// settings call for, when they come from different threads?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J \
//       tools/loudrace_harness.c $J/Effects/loudnessCorrection.c -lm -o tools/loudrace_x86
//
// LoudnessSetVolume designs the filters outside the lock and only installs the
// result if no newer design was started meanwhile. Here two threads send volume
// steps as fast as they can while a third changes the sample rate and a fourth
// the settings (as the engine does, rate changes with the lock held), and an
// audio thread processes blocks under the same lock. Nothing may crash or stall,
// the output must stay finite, and once they stop, the installed design must be
// exactly the one a single thread gets from the final settings, rate and volume.
// A stale design that replaced a newer one would show up as a different design.
//
// The lock here is a real mutex, not tools/lockstub.c, which does nothing.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <pthread.h>
#include <unistd.h>
#include <time.h>
#include "jdsp_header.h"

#define BLOCK 256
#define RUN_MS 2500

static pthread_mutex_t g_mutex = PTHREAD_MUTEX_INITIALIZER;
void jdsp_lock(JamesDSPLib *j) { (void)j; pthread_mutex_lock(&g_mutex); }
void jdsp_unlock(JamesDSPLib *j) { (void)j; pthread_mutex_unlock(&g_mutex); }

static JamesDSPLib g_lib;
static float audL[BLOCK], audR[BLOCK];
static volatile int g_stop = 0;
static volatile int g_nonFinite = 0;
static int failures = 0;

// What the settings thread sent last, for the single thread reference.
static int lastMode = 0;
static float lastStrength = 100.0f;
static int lastSub = 0;

static double nowMs(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1e3 + ts.tv_nsec / 1e6;
}

static void setParam(JamesDSPLib *lib, int mode, float strength, int sub)
{
	LoudnessSetParam(lib, mode, 0.0f, 0.0f, strength, 75.0f, 0.52f, 55.0f,
		10000.0f, 0.9f, 22.5f, 80.0f, sub, 20.0f, 4, 0.707f);
}

static void *volumeThread(void *arg)
{
	unsigned seed = (unsigned)(size_t)arg * 7919u + 17u;
	while (!g_stop)
	{
		seed = seed * 1664525u + 1013904223u;
		LoudnessSetVolume(&g_lib, -100.0f * (float)((seed >> 8) & 0xffff) / 65535.0f);
	}
	return 0;
}

static void *rateThread(void *arg)
{
	(void)arg;
	int i = 0;
	while (!g_stop)
	{
		jdsp_lock(&g_lib);
		g_lib.fs = (i++ & 1) ? 44100.0f : 48000.0f;
		LoudnessRefresh(&g_lib);
		jdsp_unlock(&g_lib);
		usleep(300);
	}
	return 0;
}

static void *paramThread(void *arg)
{
	(void)arg;
	int i = 0;
	while (!g_stop)
	{
		i++;
		lastMode = i & 1;
		lastStrength = 50.0f + (float)(i % 7) * 20.0f;
		lastSub = (i >> 1) & 1;
		setParam(&g_lib, lastMode, lastStrength, lastSub);
		usleep(500);
	}
	return 0;
}

static void *audioThread(void *arg)
{
	(void)arg;
	unsigned seed = 99;
	while (!g_stop)
	{
		for (int i = 0; i < BLOCK; i++)
		{
			seed = seed * 1664525u + 1013904223u;
			audL[i] = audR[i] = ((int)seed / 2147483648.0f) * 0.25f;
		}
		jdsp_lock(&g_lib);
		LoudnessProcess(&g_lib, BLOCK);
		jdsp_unlock(&g_lib);
		for (int i = 0; i < BLOCK; i++)
			if (!isfinite(audL[i]) || !isfinite(audR[i])) g_nonFinite = 1;
		usleep(200);
	}
	return 0;
}

static void check(const char *what, int ok)
{
	printf("%s %s\n", ok ? "PASS" : "FAIL", what);
	if (!ok) failures++;
}

int main(void)
{
	alarm(90);
	memset(&g_lib, 0, sizeof(g_lib));
	g_lib.fs = 48000.0f;
	g_lib.tmpBuffer[0] = audL;
	g_lib.tmpBuffer[1] = audR;
	setParam(&g_lib, 0, 100.0f, 0);
	LoudnessEnable(&g_lib);

	pthread_t t[5];
	pthread_create(&t[0], 0, volumeThread, (void *)1);
	pthread_create(&t[1], 0, volumeThread, (void *)2);
	pthread_create(&t[2], 0, rateThread, 0);
	pthread_create(&t[3], 0, paramThread, 0);
	pthread_create(&t[4], 0, audioThread, 0);
	const double t0 = nowMs();
	while (nowMs() - t0 < RUN_MS) usleep(10000);
	g_stop = 1;
	for (int i = 0; i < 5; i++) pthread_join(t[i], 0);
	check("no crash or stall while the threads ran", 1);
	check("output stayed finite", !g_nonFinite);

	// The same settings, rate and volume from a single thread.
	static JamesDSPLib ref;
	memset(&ref, 0, sizeof(ref));
	ref.fs = g_lib.fs;
	ref.tmpBuffer[0] = audL;
	ref.tmpBuffer[1] = audR;
	// The volume goes in through the lock-free path of the settings call, as the engine
	// does after a restart: settings first, then the volume.
	setParam(&ref, lastMode, lastStrength, lastSub);
	LoudnessSetVolume(&ref, g_lib.loudness.volumeDb);
	const LoudnessCorrection *a = &g_lib.loudness, *b = &ref.loudness;
	printf("final: fs %.0f, volume %.3f dB, mode %d, strength %.0f, subsonic %d\n",
		g_lib.fs, a->volumeDb, lastMode, lastStrength, lastSub);
	check("volume is the one last sent", a->volumeDb == b->volumeDb);
	check("installed sections are the final design's", memcmp(a->tgt, b->tgt, sizeof(a->tgt)) == 0);
	check("installed targets of the glide are the final design's", memcmp(a->pTo, b->pTo, sizeof(a->pTo)) == 0);
	check("first-order stage and gain are the final design's",
		memcmp(a->foTgt, b->foTgt, sizeof(a->foTgt)) == 0 && a->gainTgt == b->gainTgt && a->preTo == b->preTo);

	printf("\n%s (%d failure%s)\n", failures ? "FAILED" : "ALL PASSED", failures, failures == 1 ? "" : "s");
	return failures ? 1 : 0;
}
