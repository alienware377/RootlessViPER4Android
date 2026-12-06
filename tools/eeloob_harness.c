// Can a bad Liveprog script bring the audio thread down?
//
//   NDK=$LOCALAPPDATA/Android/Sdk/ndk/<ver>/toolchains/llvm/prebuilt/windows-x86_64/bin
//   J=app/src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp
//   $NDK/x86_64-linux-android29-clang -O2 -w -ffp-contract=off -I $J tools/eeloob_harness.c \
//       <engine objects> -lm -llog -o tools/eeloob_x86
//
// Scripts index memory with any number they like, and pass any number where
// a handle (string, convolver, thread, high precision float) is expected.
// Each case here runs one such script for a few blocks and checks that the
// engine survives and gives a defined answer: an index outside the script
// memory reads zero and its write is dropped, a wrong handle reads as an
// empty string or zero and does nothing. A case that crashes ends the run,
// so the name is printed (and flushed) before it starts.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>
#include "jdsp_header.h"

// pitch shifting is not under test; keep the link free of Rubber Band
int RubberBandPrepare(PitchShift *p, float fs, int formant) { return 0; }
void RubberBandProcess(PitchShift *p, const float *const *in, float *const *out, int n) { }
void RubberBandRelease(PitchShift *p) { }

static int failures = 0;
#define CHECK(cond, ...) do { int ok_ = (cond); printf("%s ", ok_ ? "PASS" : "FAIL"); printf(__VA_ARGS__); printf("\n"); if (!ok_) failures++; } while (0)

// Runs `src` for 3 blocks with a constant input and returns the last frame.
// Returns 0 when it did not compile.
static int run(const char *name, const char *src, float *l, float *r)
{
	printf("RUN %s\n", name);
	fflush(stdout);
	JamesDSPLib *d = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(d, 128, 48000);
	LiveProgEnableSlot(d, 0);
	char *s = strdup(src);
	int rc = LiveProgStringParserSlot(d, 0, s);
	free(s);
	float in[128], out[128];
	for (int i = 0; i < 64; i++) { in[2 * i] = 0.5f; in[2 * i + 1] = 0.25f; }
	for (int b = 0; b < 3; b++)
		d->processFloatMultiplexd(d, in, out, 64);
	*l = out[126];
	*r = out[127];
	JamesDSPFree(d);
	free(d);
	return rc == 1;
}

// Expected last frame; NAN means "any finite number".
static void expect(const char *name, const char *src, float el, float er)
{
	float l = -99, r = -99;
	int ok = run(name, src, &l, &r);
	int okl = isnan(el) ? isfinite(l) : fabsf(l - el) < 1e-6f;
	int okr = isnan(er) ? isfinite(r) : fabsf(r - er) < 1e-6f;
	CHECK(ok && okl && okr, "%s: got %g %g, wanted %g %g", name, l, r, el, er);
}

// Loads `first`, runs it, then loads `second` into the same slot and checks the last frame of that.
static void expectAfter(const char *name, const char *first, const char *second, float el, float er)
{
	printf("RUN %s\n", name);
	fflush(stdout);
	JamesDSPLib *d = (JamesDSPLib *)calloc(1, sizeof(JamesDSPLib));
	JamesDSPInit(d, 128, 48000);
	LiveProgEnableSlot(d, 0);
	float in[128], out[128];
	for (int i = 0; i < 64; i++) { in[2 * i] = 0.5f; in[2 * i + 1] = 0.25f; }
	char *s1 = strdup(first);
	int rc1 = LiveProgStringParserSlot(d, 0, s1);
	free(s1);
	d->processFloatMultiplexd(d, in, out, 64);
	char *s2 = strdup(second);
	int rc2 = LiveProgStringParserSlot(d, 0, s2);
	free(s2);
	for (int b = 0; b < 3; b++)
		d->processFloatMultiplexd(d, in, out, 64);
	float l = out[126], r = out[127];
	JamesDSPFree(d);
	free(d);
	CHECK(rc1 == 1 && rc2 == 1 && fabsf(l - el) < 1e-6f && fabsf(r - er) < 1e-6f,
		"%s: got %g %g, wanted %g %g", name, l, r, el, er);
}

int main(int argc, char **argv)
{
	JamesDSPGlobalMemoryAllocation();
	if (argc > 1)
	{
		float l, r;
		run("script from the command line", argv[1], &l, &r);
		printf("%g %g\n", l, r);
		return 0;
	}

	printf("== script memory ==\n");
	expect("write past the end reads zero",
		"@init\np = 20000000;\n@sample\np[0] = 0.5; spl0 = p[0]; spl1 = 0.25;\n", 0.0f, 0.25f);
	expect("last float of the memory still works",
		"@init\nq = 16777215; q[0] = 0.75; r = 16777216; r[0] = 0.5;\n@sample\nspl0 = q[0]; spl1 = r[0];\n", 0.75f, 0.0f);
	expect("negative index means slot 0, as on ARM",
		"@init\nz = 0; z[0] = 0.25; n = -5;\n@sample\nn[0] = 0.9; spl0 = z[0]; spl1 = n[0];\n", 0.9f, 0.9f);
	expect("index just below zero still means slot 0",
		"@init\nz = 0; z[0] = 0.25; m = -0.5;\n@sample\nm[0] = 0.6; spl0 = z[0]; spl1 = 0;\n", 0.6f, 0.0f);
	expect("indexes past the end and infinity read zero",
		"@init\ninf = 1e30 * 1e30; a = 4000000000; b = 1e30;\n"
		"@sample\n"
		"a[0] = 1; b[0] = 1; inf[0] = 1;\n"
		"spl0 = a[0] + b[0] + inf[0]; spl1 = 0.5;\n", 0.0f, 0.5f);
	expect("huge negative, minus infinity and NaN mean slot 0, as on ARM",
		"@init\ninf = 1e30 * 1e30; nan = inf - inf; z = 0; z[0] = 0.25; c = -1e30; d = -inf;\n"
		"@sample\n"
		"z[0] = 0.25; c[0] = 0.5; spl0 = z[0]; z[0] = 0.25; d[0] = 0.625; spl1 = z[0]; z[0] = 0.25; nan[0] = 0.75; spl1 = spl1 + z[0] * 0.25;\n", 0.5f, 0.625f + 0.1875f);
	expect("fill and copy with a NaN or negative destination work on slot 0",
		"@init\ninf = 1e30 * 1e30; nan = inf - inf; z = 0;\n"
		"memset(nan, 0.5, 2); memset(z + 2, 0.25, 1);\n"
		"@sample\nspl0 = z[0]; spl1 = z[1] + z[2];\n", 0.5f, 0.75f);
	expect("index in an expression with an offset",
		"@init\nbase = 16777000; i = 0;\n@sample\ni = 0; loop(300, (base + i)[0] = 0.5; i += 1;); spl0 = 0.125; spl1 = 0.25;\n", 0.125f, 0.25f);
	expect("copy, fill and scan from outside the memory",
		"@init\nx = 3000000000; y = 4000000000; z = 0; z[0] = 0.75;\n"
		"memset(x, 1, 100); memcpy(x, y, 50); memcpy(z + 10, x, 200); memcpy(x, z, 200);\n"
		"memset(100, 1, x); memcpy(100, 5000, x); memcpy(5000, 100, y);\n"
		"@sample\n"
		"t = maxVec(x, 100) + minVec(y, 100) + meanVec(x, 50);\n"
		"spl0 = z[0]; spl1 = 0.5;\n", 0.75f, 0.5f);
	expect("transforms from outside the memory",
		"@init\nx = 3000000000;\n@sample\nfft(x, 64); ifft(x, 32768); fft_real(x, 1024); fft_permute(x, 64); spl0 = 0.375; spl1 = 0.5;\n", 0.375f, 0.5f);
	expect("transform that runs over the end",
		"@init\nx = 16777000;\n@sample\nfft(x, 1024); fft_real(x, 32768); spl0 = 0.375; spl1 = 0.5;\n", 0.375f, 0.5f);
	expect("matrix and filter helpers from outside the memory",
		"@init\nx = 3000000000; z = 0;\n@sample\nt = det(x, 3, 3); transpose(x, 2, 2, x); inv(x, 2, 2, x); spl0 = 0.25; spl1 = 0.5;\n", 0.25f, 0.5f);

	expectAfter("scratch floats are clean after a reload",
		"@init\nx = 3000000000; m = 100; m[0] = 1; m[1] = 2; m[2] = 3; m[3] = 4;\ntranspose(m, 2, 2, x);\n@sample\nspl0 = 0.5; spl1 = 0.5;\n",
		"@init\nx = 3000000000;\n@sample\nspl0 = det(x, 2, 2) == 0 ? 0.25 : 0.1; spl1 = 0.5;\n", 0.25f, 0.5f);

	printf("== handles ==\n");
	expect("convolver handle that does not exist",
		"@init\nir = 1000; i = 0; loop(64, ir[i] = 0.01; i += 1;);\n"
		"@sample\nConv1DProcess(999, 0); Conv1DProcess(-3, 0); Conv1DProcess(4000000000, 0); Conv1DProcess(1e30, 0, 0);\n"
		"spl0 = 0.125; spl1 = 0.5;\n", 0.125f, 0.5f);
	expect("convolver on buffers outside the memory",
		"@init\nir = 1000; i = 0; loop(64, ir[i] = 0.01; i += 1;);\nh = Conv1DInit(256, 64, ir);\n"
		"r1 = Conv1DInit(256, 64, 3000000000); r2 = Conv1DInit(256, 1e9, ir); r3 = Conv1DInit(256, 64, 16777200);\n"
		"@sample\nConv1DProcess(h, 3000000000); Conv1DProcess(h, 16777200); Conv1DProcess(h, -50);\n"
		"spl0 = (r1 < 0 && r2 < 0 && r3 < 0) ? 0.5 : 0.1; spl1 = h >= 0 ? 0.25 : 0.1;\n", 0.5f, 0.25f);
	expect("convolver that was freed, and handles of the wrong kind",
		"@init\nir = 1000; i = 0; loop(64, ir[i] = 0.01; i += 1;);\nx = xFloatF(1.5); h = Conv1DInit(256, 64, ir);\n"
		"s = \"abc\"; DeleteSysVariable(h);\n"
		"@sample\nConv1DProcess(h, 5000); Conv1DProcess(s, 5000); Conv1DProcess(x, 5000);\n"
		"spl0 = strlen(h) + strlen(x) == 0 ? 0.25 : 0.1; spl1 = (xF2f32(s) == 0 && xF2f32(h) == 0 && xF2f32(x) == 1.5) ? 0.5 : 0.1;\n", 0.25f, 0.5f);
	expect("strings from ids that are not strings",
		"@init\ndone = 0;\n"
		"@sample\n"
		"done == 0 ? (printf(12345); printf(-7); printf(1e30); printf(0 / 0); sprintf(5555, 7777); sprintf(5555, 7777, 1, 2);\n"
		"base64_encode(5555, 6666, 10); base64_decode(5555, 6666, 10); done = 1;);\n"
		"spl0 = strlen(99999) + strlen(-3) + strcmp(1e9, -4) + strncmp(5555, 6666, 3) + stricmp(4e9, 7) + 0.5;\n"
		"spl1 = match(\"%d\", 8888) + 0.25;\n", 0.5f, 0.25f);
	expect("string that was freed twice",
		"@init\ns = \"abc\"; DeleteSysVariable(s); DeleteSysVariable(s); DeleteSysVariable(-5); DeleteSysVariable(1e30);\ndone = 0;\n"
		"@sample\ndone == 0 ? (printf(s); sprintf(s, \"%d\", 5); done = 1;);\n"
		"spl0 = strlen(s) + 0.25; spl1 = 0.5;\n", 0.25f, 0.5f);
	expect("high precision numbers from wrong handles",
		"@init\ns = \"abc\";\n"
		"@sample\n"
		"r = xAdd(999, 998); q = xMul(s, -4); a = xqfmod(999, 998, 997); b = xDiv(1e30, 4000000000); c = xsqrt(0 / 0);\n"
		"spl0 = xF2f32(r) + xF2f32(q) + xF2f32(a) + xF2f32(b) + xF2f32(c) + 0.125; spl1 = 0.5;\n", 0.125f, 0.5f);
	expect("threads from wrong handles",
		"@init\ns = \"abc\";\n@sample\nThreadCreate(999); ThreadJoin(999); ThreadCreate(-1); ThreadJoin(s); ThreadCreate(1e30);\n"
		"spl0 = 0.375; spl1 = 0.5;\n", 0.375f, 0.5f);
	expect("handle table fills up after repeated frees",
		"@init\ni = 0; loop(25, h = xFloatF(1.5); i += 1;);\n"
		"DeleteSysVariable(h); DeleteSysVariable(h); DeleteSysVariable(h); DeleteSysVariable(h - 1); DeleteSysVariable(h - 1);\n"
		"i = 0; loop(200, h2 = xFloatF(2.5); i += 1;);\n"
		"@sample\nspl0 = xF2f32(h2) * 0.1; spl1 = 0.5;\n", 0.25f, 0.5f);
	expect("handle from before a reset",
		"@init\ndone = 0;\n"
		"@sample\ndone == 0 ? (h = xFloatF(3); resetSysMemRegion(); x = xF2f32(h); y = strlen(h); done = 1;);\n"
		"spl0 = x + y + 0.25; spl1 = 0.5;\n", 0.25f, 0.5f);

	printf("== results that are not numbers ==\n");
	expect("a script that returns NaN and infinity gives silence",
		"@init\ninf = 1e30 * 1e30; nan = inf - inf;\n@sample\nspl0 = nan; spl1 = inf;\n", 0.0f, 0.0f);
	expect("a bad sample does not disturb the next ones",
		"@init\ninf = 1e30 * 1e30; nan = inf - inf; c = 0;\n@sample\nc += 1; spl0 = (c % 2) ? nan : 0.25; spl1 = (c % 2) ? -inf : 0.5;\n", 0.25f, 0.5f);
	expect("variables keep their value from one sample to the next",
		"@init\nc = 0;\n@sample\nc += 1; spl0 = c == 192 ? 0.125 : 0; spl1 = 0.5;\n", 0.125f, 0.5f);

	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
