// Are the resampler and FFT tables built only when needed, and still exact?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/eellazy_harness.c \
//       <engine objects> -lm -llog -lpthread -o tools/eellazy_x86
//
// The engine used to build about 1.4 MB of resampler tables and 0.6 MB of FFT
// tables when it started. They are now built on first use. Checks: the
// output of the resampler is the same bit for bit (RESAMPLE lines are for
// diffing two builds), a table freed with the last engine is built again for
// the next one, scripts that transform still give the same samples when the
// first transform happens on the audio thread, and several threads asking at
// once get a complete table. TIME and RSS lines show what start-up costs.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include <stdint.h>
#include <pthread.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }

extern void JamesDSPOfflineResampling(float const *in, float *out, size_t lenIn, size_t lenOut, int channels, double src_ratio);

static int failures = 0;
#define CHECK(cond, ...) do { int ok_ = (cond); printf("%s ", ok_ ? "PASS" : "FAIL"); printf(__VA_ARGS__); printf("\n"); if (!ok_) failures++; } while (0)

static double nowMs(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}
static long rssKb(void)
{
	FILE *f = fopen("/proc/self/status", "r");
	char line[256];
	long kb = -1;
	if (!f) return -1;
	while (fgets(line, sizeof(line), f))
		if (!strncmp(line, "VmRSS:", 6)) { kb = atol(line + 6); break; }
	fclose(f);
	return kb;
}
static uint32_t hashf(uint32_t h, float x)
{
	uint32_t b; memcpy(&b, &x, 4);
	return (h ^ b) * 16777619u;
}

// Resamples a fixed signal and returns the hash of the result.
static uint32_t resample(int channels, int rateIn, int rateOut, double *ms)
{
	const int lenIn = rateIn;
	const int lenOut = (int)ceil((double)lenIn * rateOut / rateIn);
	float *in = (float *)malloc((size_t)lenIn * channels * sizeof(float));
	float *out = (float *)calloc((size_t)lenOut * channels, sizeof(float));
	unsigned int seed = 777;
	for (int i = 0; i < lenIn * channels; i++)
	{
		seed = seed * 1664525u + 1013904223u;
		in[i] = (float)((int)(seed >> 8) - 8388608) / 8388608.0f * 0.3f + 0.2f * sinf(0.05f * (float)(i / channels));
	}
	double t0 = nowMs();
	JamesDSPOfflineResampling(in, out, lenIn, lenOut, channels, (double)rateOut / rateIn);
	if (ms) *ms = nowMs() - t0;
	uint32_t h = 2166136261u;
	for (int i = 0; i < lenOut * channels; i++) h = hashf(h, out[i]);
	free(in); free(out);
	return h;
}

static float scriptRun(const char *src, double *loadMs)
{
	JamesDSPLib *d = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(d, 128, 48000);
	LiveProgEnableSlot(d, 0);
	char *s = strdup(src);
	double t0 = nowMs();
	int rc = LiveProgStringParserSlot(d, 0, s);
	if (loadMs) *loadMs = nowMs() - t0;
	free(s);
	float in[256], out[256];
	uint32_t h = 2166136261u;
	for (int b = 0; b < 20; b++)
	{
		for (int i = 0; i < 128; i++) { in[2 * i] = 0.3f * sinf(0.07f * (b * 128 + i)); in[2 * i + 1] = 0.2f * cosf(0.03f * (b * 128 + i)); }
		d->processFloatMultiplexd(d, in, out, 128);
		for (int i = 0; i < 256; i++) h = hashf(h, out[i]);
	}
	JamesDSPFree(d);
	free(d);
	return rc == 1 ? (float)(h & 0xffffff) : -1.0f;
}

static const char *fftSrc =
	"@init\nb = 1000; i = 0; loop(64, b[i * 2] = sin(i); b[i * 2 + 1] = 0; i += 1;);\n"
	"@sample\nfft(b, 64); ifft(b, 64); spl0 = spl0 + b[3] * 1e-4;\n";
static const char *plainSrc = "@init\nx = 0.5;\n@sample\nspl0 = spl0 * x;\n";

static void *askTogether(void *arg)
{
	*(uint32_t *)arg = resample(2, 44100, 48000, NULL);
	return NULL;
}

int main(void)
{
	long r0 = rssKb();
	double t0 = nowMs();
	JamesDSPGlobalMemoryAllocation();
	double t1 = nowMs();
	long r1 = rssKb();
	printf("TIME engine start tables: %.3f ms\n", t1 - t0);
	printf("RSS before %ld KiB, after start %ld KiB, grew %ld KiB\n", r0, r1, r1 - r0);

	printf("== resampler ==\n");
	double ms1, ms2;
	uint32_t a = resample(2, 44100, 48000, &ms1);
	uint32_t b = resample(2, 44100, 48000, &ms2);
	printf("TIME first resample %.3f ms, second %.3f ms\n", ms1, ms2);
	printf("RSS after resampling %ld KiB\n", rssKb());
	printf("RESAMPLE 2ch 44100 to 48000 %08x\n", (unsigned)a);
	printf("RESAMPLE 1ch 48000 to 44100 %08x\n", (unsigned)resample(1, 48000, 44100, NULL));
	printf("RESAMPLE 6ch 44100 to 96000 %08x\n", (unsigned)resample(6, 44100, 96000, NULL));
	printf("RESAMPLE 2ch 96000 to 44100 %08x\n", (unsigned)resample(2, 96000, 44100, NULL));
	CHECK(a == b, "the second resample of the same signal is identical (%08x)", (unsigned)a);

	JamesDSPGlobalMemoryDeallocation();
	JamesDSPGlobalMemoryAllocation();
	uint32_t c = resample(2, 44100, 48000, NULL);
	CHECK(c == a, "after the tables were freed with the last engine and the next started, same result (%08x)", (unsigned)c);

	printf("== fft scripts ==\n");
	double plainMs, fftMs;
	float p = scriptRun(plainSrc, &plainMs);
	float f = scriptRun(fftSrc, &fftMs);
	float f2 = scriptRun(fftSrc, NULL);
	printf("TIME load of a plain script %.3f ms, of an fft script %.3f ms\n", plainMs, fftMs);
	printf("RSS after fft script %ld KiB\n", rssKb());
	printf("FFTSCRIPT %.0f\n", f);
	CHECK(p >= 0 && f >= 0 && f == f2, "fft script runs and repeats (%.0f)", f);

	printf("== several threads at once ==\n");
	JamesDSPGlobalMemoryDeallocation();
	JamesDSPGlobalMemoryAllocation();
	pthread_t th[4];
	uint32_t res[4];
	for (int i = 0; i < 4; i++) pthread_create(&th[i], NULL, askTogether, &res[i]);
	for (int i = 0; i < 4; i++) pthread_join(th[i], NULL);
	CHECK(res[0] == a && res[1] == a && res[2] == a && res[3] == a, "four threads resampling for the first time all get the same result");

	// what starting an engine costs once the code is warm
	double best = 1e30;
	for (int i = 0; i < 20; i++)
	{
		JamesDSPGlobalMemoryDeallocation();
		double s0 = nowMs();
		JamesDSPGlobalMemoryAllocation();
		double dt = nowMs() - s0;
		if (dt < best) best = dt;
	}
	printf("TIME engine start, best of 20: %.3f ms\n", best);

	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
