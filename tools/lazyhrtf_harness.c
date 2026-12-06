// Are the crossfeed's HRTF blobs only decoded when the crossfeed needs them?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   Compile every engine source (jdsp/*.c, Effects/**/*.c, generalDSP/*.c) with
//       $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -fPIC -c
//   then
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/lazyhrtf_harness.c \
//       <engine objects> -lm -llog -o tools/lazyhrtf_x86
//
// Every engine used to decode the 202 KB CCConv FLAC and resample all the HRTF
// sets when it was created, and again on every rate change with the engine
// lock held, although only the crossfeed reads them. Now they are built the
// first time the crossfeed is switched on.
//
// Default run, engine only:
//   - nothing is decoded after JamesDSPInit, or after a rate change
//   - the first CrossfeedEnable decodes them for the current rate
//   - all six modes then give finite sound at 48000 and 44100
//   - a rate change followed by an enable rebuilds them for the new rate
//   - an engine that never uses the crossfeed holds no blob memory
//   - rate changes, enables and the audio thread overlapping (2 s, three threads)
//
// Other modes, for numbers across builds (compile this file against each tree):
//   lazyhrtf_x86 time               microseconds for JamesDSPInit, for a rate change, and for a first crossfeed enable
//   lazyhrtf_x86 dump <file> <fs> <mode>   crossfeed output for a fixed signal
//   lazyhrtf_x86 diff <a> <b>       largest absolute difference between two dumps
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include <pthread.h>
#include <unistd.h>
#include <sys/wait.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }
void setStdOutHandler(void *f, void *u) { (void)f; (void)u; }
int isStdOutHandlerSet(void) { return 0; }

extern char benchmarkEnable;
static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL: " __VA_ARGS__); printf("\n"); } } while (0)

#define N 480
static float in[N * 2], out[N * 2];

static double now(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec + t.tv_nsec * 1e-9;
}
static void fill(long pos, double rate)
{
	for (int i = 0; i < N; i++)
	{
		const double t = (double)(pos + i) / rate;
		in[2 * i] = 0.4f * (float)sin(2 * M_PI * 300.0 * t) + 0.1f * (float)sin(2 * M_PI * 5000.0 * t);
		in[2 * i + 1] = 0.3f * (float)sin(2 * M_PI * 700.0 * t);
	}
}
static JamesDSPLib *make(void)
{
	JamesDSPLib *d = (JamesDSPLib *)malloc(sizeof(JamesDSPLib));
	JamesDSPInit(d, 128, 48000.0f);
	return d;
}
static int blobsHeld(JamesDSPLib *d)
{
	return d->blobsCh1[0] != 0 || d->hrtfblobsResampled[0] != 0;
}
// Runs 20 blocks in a mode; returns the largest sample, or -1 if anything was not finite.
static double runMode(JamesDSPLib *d, int mode, double rate, float *dump)
{
	CrossfeedChangeMode(d, mode);
	CrossfeedEnable(d, 1);
	double peak = 0;
	for (int b = 0; b < 20; b++)
	{
		fill((long)b * N, rate);
		d->processFloatMultiplexd(d, in, out, N);
		if (dump) memcpy(dump + (size_t)b * N * 2, out, N * 2 * sizeof(float));
		for (int i = 0; i < N * 2; i++)
		{
			if (!isfinite(out[i])) return -1;
			if (fabs(out[i]) > peak) peak = fabs(out[i]);
		}
	}
	return peak;
}

static void selfTest(void)
{
	JamesDSPLib *d = make();
	CHECK(!blobsHeld(d), "blobs decoded by JamesDSPInit");
	JamesDSPSetSampleRate(d, 44100.0f, 0);
	CHECK(!blobsHeld(d), "blobs decoded by a rate change");
	const double peak = runMode(d, 3, 44100.0, 0);
	CHECK(blobsHeld(d), "blobs missing after the crossfeed was enabled");
	CHECK(peak > 0.05, "mode 3 at 44100 gave peak %g", peak);
	const int len441 = d->blobsResampledLen;
	printf("lazy: after the first enable at 44100 the short blobs are %d long\n", len441);
	for (int mode = 0; mode < 6; mode++)
	{
		const double p = runMode(d, mode, 44100.0, 0);
		printf("lazy: mode %d at 44100: peak %.3f\n", mode, p);
		CHECK(p > 0.05, "mode %d at 44100 gave peak %g", mode, p);
	}
	JamesDSPSetSampleRate(d, 48000.0f, 0);
	for (int mode = 0; mode < 6; mode++)
	{
		const double p = runMode(d, mode, 48000.0, 0);
		CHECK(p > 0.05, "mode %d at 48000 gave peak %g", mode, p);
	}
	CHECK(d->blobsResampledLen > len441, "blobs not rebuilt for 48000 (%d against %d)", d->blobsResampledLen, len441);
	JamesDSPFree(d);
	free(d);

	// An engine that never turns the crossfeed on holds none of it, and frees cleanly.
	d = make();
	for (int b = 0; b < 5; b++)
	{
		fill((long)b * N, 48000.0);
		d->processFloatMultiplexd(d, in, out, N);
	}
	CHECK(!blobsHeld(d), "blobs held by an engine that never used the crossfeed");
	CrossfeedEnable(d, 0);
	CHECK(!blobsHeld(d), "a refresh of a disabled crossfeed decoded the blobs");
	JamesDSPFree(d);
	free(d);

	// With cached benchmarks every block size change refreshes the convolvers
	// on the audio thread; it must not decode blobs for a crossfeed that is off.
	benchmarkEnable = 1;
	d = make();
	for (int b = 0; b < 4; b++)
	{
		fill((long)b * N, 48000.0);
		d->processFloatMultiplexd(d, in, out, b & 1 ? N : N / 2);
	}
	benchmarkEnable = 0;
	CHECK(!blobsHeld(d), "the audio thread's refresh decoded blobs for an unused crossfeed");
	JamesDSPFree(d);
	free(d);
}

// The blobs are swapped in under the lock but built outside it, so a rate
// change, an enable and the audio thread all overlap. 2 s in a child with an
// alarm: no crash, no freeze, finite output.
static JamesDSPLib *rd;
static volatile int rstop = 0;
static volatile long rblocks = 0, rbad = 0;
static void *raudio(void *a)
{
	(void)a;
	static float ri[N * 2], ro[N * 2];
	for (long k = 0; !rstop; k++)
	{
		for (int i = 0; i < N * 2; i++) ri[i] = 0.2f * (float)sin(0.05 * (double)(k * N * 2 + i));
		rd->processFloatMultiplexd(rd, ri, ro, N);
		for (int i = 0; i < N * 2; i++) if (!isfinite(ro[i])) { rbad++; break; }
		rblocks++;
	}
	return 0;
}
static void *rrate(void *a)
{
	(void)a;
	for (int k = 0; !rstop; k++)
		JamesDSPSetSampleRate(rd, (k & 1) ? 44100.0f : 48000.0f, 0);
	return 0;
}
static void *rxf(void *a)
{
	(void)a;
	for (int k = 0; !rstop; k++)
	{
		CrossfeedChangeMode(rd, k % 6);
		CrossfeedEnable(rd, 1);
		if (k % 7 == 0) CrossfeedDisable(rd);
	}
	return 0;
}
static int raceChild(void)
{
	alarm(15);
	rd = make();
	pthread_t t[3];
	pthread_create(&t[0], 0, raudio, 0);
	pthread_create(&t[1], 0, rrate, 0);
	pthread_create(&t[2], 0, rxf, 0);
	sleep(2);
	rstop = 1;
	for (int i = 0; i < 3; i++) pthread_join(t[i], 0);
	printf("race: %ld blocks, %ld with non-finite output\n", rblocks, rbad);
	return rbad != 0;
}
static void race(void)
{
	fflush(stdout);
	pid_t pid = fork();
	if (!pid)
	{
		const int r = raceChild();
		fflush(stdout);
		_exit(r);
	}
	int st = 0;
	waitpid(pid, &st, 0);
	const int ok = WIFEXITED(st) && !WEXITSTATUS(st);
	printf("race: %s\n", ok ? "ok" : WIFSIGNALED(st) ? (WTERMSIG(st) == SIGALRM ? "FAIL (froze)" : "FAIL (crashed)") : "FAIL (bad output)");
	if (!ok) failures++;
}
static void timing(void)
{
	double init = 1e30, rate = 1e30, enable = 1e30;
	for (int rep = 0; rep < 15; rep++)
	{
		double t0 = now();
		JamesDSPLib *d = make();
		double t1 = now();
		JamesDSPSetSampleRate(d, 44100.0f, 0);
		double t2 = now();
		CrossfeedChangeMode(d, 3);
		CrossfeedEnable(d, 1);
		double t3 = now();
		if (t1 - t0 < init) init = t1 - t0;
		if (t2 - t1 < rate) rate = t2 - t1;
		if (t3 - t2 < enable) enable = t3 - t2;
		JamesDSPFree(d);
		free(d);
	}
	printf("time (best of 15): JamesDSPInit %.0f us, SetSampleRate(48000 to 44100) %.0f us, first CrossfeedEnable %.0f us\n", init * 1e6, rate * 1e6, enable * 1e6);
}
static int dump(const char *path, double fs, int mode)
{
	float *buf = (float *)malloc((size_t)N * 20 * 2 * sizeof(float));
	JamesDSPLib *d = make();
	JamesDSPSetSampleRate(d, (float)fs, 0);
	runMode(d, mode, fs, buf);
	FILE *f = fopen(path, "wb");
	if (!f) return 1;
	fwrite(buf, sizeof(float), (size_t)N * 20 * 2, f);
	fclose(f);
	JamesDSPFree(d);
	free(d);
	free(buf);
	return 0;
}
static int diffFiles(const char *pa, const char *pb)
{
	FILE *fa = fopen(pa, "rb"), *fb = fopen(pb, "rb");
	if (!fa || !fb) return 1;
	double worst = 0;
	float x, y;
	long n = 0;
	while (fread(&x, 4, 1, fa) == 1 && fread(&y, 4, 1, fb) == 1)
	{
		const double e = fabs((double)x - (double)y);
		if (e > worst) worst = e;
		n++;
	}
	printf("%ld samples, max abs diff %.3g\n", n, worst);
	return 0;
}

int main(int argc, char **argv)
{
	JamesDSPGlobalMemoryAllocation();
	if (argc >= 2 && !strcmp(argv[1], "time")) { timing(); return 0; }
	if (argc >= 5 && !strcmp(argv[1], "dump")) return dump(argv[2], atof(argv[3]), atoi(argv[4]));
	if (argc >= 4 && !strcmp(argv[1], "diff")) return diffFiles(argv[2], argv[3]);
	selfTest();
	race();
	printf(failures ? "FAILED (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
