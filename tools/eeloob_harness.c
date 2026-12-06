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

int main(void)
{
	JamesDSPGlobalMemoryAllocation();

	printf("== script memory ==\n");
	expect("write past the end reads zero",
		"@init\np = 20000000;\n@sample\np[0] = 0.5; spl0 = p[0]; spl1 = 0.25;\n", 0.0f, 0.25f);
	expect("last float of the memory still works",
		"@init\nq = 16777215; q[0] = 0.75; r = 16777216; r[0] = 0.5;\n@sample\nspl0 = q[0]; spl1 = r[0];\n", 0.75f, 0.0f);
	expect("negative index does not alias slot 0",
		"@init\nz = 0; z[0] = 0.25; n = -5;\n@sample\nn[0] = 0.9; spl0 = z[0]; spl1 = n[0];\n", 0.25f, 0.0f);
	expect("index just below zero still means slot 0",
		"@init\nz = 0; z[0] = 0.25; m = -0.5;\n@sample\nm[0] = 0.6; spl0 = z[0]; spl1 = 0;\n", 0.6f, 0.0f);
	expect("huge, infinite and not-a-number indexes",
		"@init\ninf = 1e30 * 1e30; nan = inf - inf; a = 4000000000; b = 1e30; c = -1e30; d = -inf;\n"
		"@sample\n"
		"a[0] = 1; b[0] = 1; c[0] = 1; d[0] = 1; inf[0] = 1; nan[0] = 1;\n"
		"spl0 = a[0] + b[0] + c[0] + d[0] + inf[0] + nan[0]; spl1 = 0.5;\n", 0.0f, 0.5f);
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

	printf(failures ? "FAIL (%d)\n" : "PASS\n", failures);
	return failures != 0;
}
