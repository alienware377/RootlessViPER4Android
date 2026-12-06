#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <float.h>
#include "../jdsp_header.h"
void MultimodalEqualizerConstructor(JamesDSPLib *jdsp)
{
	double freqAx[NUMPTS] = { 25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0, 1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0 };
	memcpy(jdsp->mEQ.freq + 1, freqAx, NUMPTS * sizeof(double));
	jdsp->mEQ.freq[NUMPTS + 1] = 24000.0;
	memset(jdsp->mEQ.z1_AL, 0, sizeof(jdsp->mEQ.z1_AL));
	memset(jdsp->mEQ.z2_AL, 0, sizeof(jdsp->mEQ.z2_AL));
	memset(jdsp->mEQ.z1_AR, 0, sizeof(jdsp->mEQ.z1_AR));
	memset(jdsp->mEQ.z2_AR, 0, sizeof(jdsp->mEQ.z2_AR));
	initIerper(&jdsp->mEQ.pch1, NUMPTS + 2);
	initIerper(&jdsp->mEQ.pch2, NUMPTS + 2);
	jdsp->mEQ.instance.filterLen = InitArbitraryEq(&jdsp->mEQ.instance.coeffGen, 0);
	FFTConvolver2x2Init(&jdsp->mEQ.instance.convState);
	FFTConvolver2x2Init(&jdsp->mEQ.conv);
	float *kDelta = (float*)malloc(jdsp->mEQ.instance.filterLen * sizeof(float));
	memset(kDelta, 0, jdsp->mEQ.instance.filterLen * sizeof(float));
	kDelta[0] = 1.0f;
	FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.instance.convState, jdsp->convBlock, kDelta, kDelta, jdsp->mEQ.instance.filterLen);
	FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.conv, jdsp->convBlock, kDelta, kDelta, jdsp->mEQ.instance.filterLen);
	/* The generator keeps the last filter it designed, and a later partition
	   change reloads from it, so it starts out as what the convolvers hold. */
	memcpy(jdsp->mEQ.instance.coeffGen.impulseResponse, kDelta, jdsp->mEQ.instance.filterLen * sizeof(float));
	free(kDelta);
}
void MultimodalEqualizerDestructor(JamesDSPLib *jdsp)
{
	freeIerper(&jdsp->mEQ.pch1);
	freeIerper(&jdsp->mEQ.pch2);
	EqNodesFree(&jdsp->mEQ.instance.coeffGen);
	FFTConvolver2x2Free(&jdsp->mEQ.instance.convState);
	FFTConvolver2x2Free(&jdsp->mEQ.conv);
}
void HSHOResponse(double fs, double fc, unsigned int filterOrder, double gain, double overallGainDb, unsigned int queryPts, double *dispFreq, double *cplxRe, double *cplxIm)
{
	unsigned int L = filterOrder >> 1;
	double *sRe = (double *)malloc(queryPts * sizeof(double));
	double *sIm = (double *)malloc(queryPts * sizeof(double));
	double *s2Re = (double *)malloc(queryPts * sizeof(double));
	double *s2Im = (double *)malloc(queryPts * sizeof(double));
	for (unsigned int j = 0; j < queryPts; j++)
	{
		double digw = dispFreq[j] / fs * 2.0 * M_PI;
		sRe[j] = cos(digw);
		sIm[j] = sin(digw);
		s2Re[j] = sRe[j] * sRe[j] - sIm[j] * sIm[j];
		s2Im[j] = sRe[j] * sIm[j] + sIm[j] * sRe[j];
	}
	double Dw = M_PI * (0.5 - fc / fs);
	double GB = (1.0 / sqrt(2.0)) * gain;
	double G = pow(10.0, gain / 20.0);
	double overallGain = pow(10.0, overallGainDb / 20.0);
	if (G == 1.0)
		goto scalar_gain;
	GB = pow(10.0, GB / 20.0);
	double gR;
	if (fabs(GB * GB - 1) < DBL_EPSILON)
		gR = 0.0;
	else
		gR = (G * G - GB * GB) / (GB * GB - 1);
	double reci1Ord = 1.0 / filterOrder;
	double ratOrd = pow(gR, reci1Ord);
	double sDw = sin(Dw);
	double sDw2 = sDw * sDw;
	double cDw = cos(Dw);
	double cDw2 = cDw * cDw;
	double ratRO = pow(gR, 1.0 / (2 * filterOrder));
	double g2reO = pow(G, 2.0 * reci1Ord);
	double gP1 = pow(G, 1.0 / filterOrder);
	double t2 = 2 * g2reO * sDw2;
	double t4 = cDw2 * ratOrd;
	double t5 = 2 * cDw2 * ratOrd;
	double t8 = cDw2 * ratOrd;
	double t10 = g2reO * sDw2;
	double t11 = 2 * sDw2;
	double t12 = 2 * t8;
	double t13 = 2 * gP1 * cDw * sDw * ratRO;
	double t14 = g2reO * sDw2 + cDw2 * ratOrd;
	double t15 = 2 * cDw * sDw * ratRO;
	double t16 = sDw2 + cDw2 * ratOrd;
	for (unsigned int i = 0; i < L; i++)
	{
		double si = sin((2 * (i + 1) - 1.0) * M_PI / (2.0 * filterOrder));
		double t6 = t13 * si;
		double t1 = t14 - t6;
		double t9 = t15 * si;
		double t7 = t16 - t9;
		for (unsigned int j = 0; j < queryPts; j++)
		{
			double k1Re = (t1 - t2 * sRe[j] + t5 * sRe[j] + t10 * s2Re[j] + t4 * s2Re[j] + t6 * s2Re[j]);
			double k1Im = (-t2 * sIm[j] + t5 * sIm[j] + t10 * s2Im[j] + t4 * s2Im[j] + t6 * s2Im[j]);
			double k2Re = (t7 + s2Re[j] * sDw2 - t11 * sRe[j] + s2Re[j] * t8 + sRe[j] * t12 + s2Re[j] * t9);
			double k2Im = (s2Im[j] * sDw2 - t11 * sIm[j] + s2Im[j] * t8 + sIm[j] * t12 + s2Im[j] * t9);
			double cplx2Re, cplx2Im;
			cdivid(k1Re, k1Im, k2Re, k2Im, &cplx2Re, &cplx2Im);
			complexMultiplication(cplxRe[j], cplxIm[j], cplx2Re, cplx2Im, &cplxRe[j], &cplxIm[j]);
		}
	}
scalar_gain:
	free(sRe);
	free(sIm);
	free(s2Re);
	free(s2Im);
	for (unsigned int j = 0; j < queryPts; j++)
	{
		cplxRe[j] *= overallGain;
		cplxIm[j] *= overallGain;
	}
}
unsigned int HSHOSVF(double fs, double fc, unsigned int filterOrder, double gain, double overallGainDb, float *c1, float *c2, float *d0, float *d1, float *overallGain)
{
	*overallGain = (float)pow(10.0, overallGainDb / 20.0);
	if (fabs(gain) < 8.0 * DBL_EPSILON)
		return 0;
	unsigned int L = filterOrder >> 1;
	double Dw = M_PI * (fc / fs - 0.5);
	double GB = pow(10.0, ((1.0 / sqrt(2.0)) * gain / 20.0));
	double G = pow(10.0, gain / 20.0);
	double gR = (G * G - GB * GB) / (GB * GB - 1);
	double reci1Ord = 1.0 / filterOrder;
	double ratOrd = pow(gR, reci1Ord);
	double ntD = tan(Dw);
	double ntD2 = ntD * ntD;
	double stD = sin(Dw);
	double ctD = cos(Dw);
	double ratRO = pow(gR, 1.0 / (2 * filterOrder));
	double gP1 = pow(G, 1.0 / filterOrder);
	double gP2 = pow(G, 2.0 / filterOrder);
	for (unsigned int i = 0; i < L; i++)
	{
		double si = sin((2 * (i + 1) - 1.0) * M_PI / (2.0 * filterOrder));
		c1[i] = (float)(2.0 - 2.0 * (ntD2 - ratOrd) / (ntD2 + ratOrd - 2.0 * ratRO * ntD * si));
		c2[i] = (float)((ratRO * ctD) / (ratRO * ctD - si * stD));
		d0[i] = (float)((ratOrd + gP2 * ntD2 - 2.0 * gP1 * ratRO * ntD * si) / (ntD2 + ratOrd - 2.0 * ratRO * ntD * si));
		d1[i] = (float)((ratRO * ctD - gP1 * si * stD) / (ratRO * ctD - si * stD));
	}
	return L;
}
double reverseProjectX(double pos, double MIN_FREQ, double MAX_FREQ)
{
	double minPos = log(MIN_FREQ);
	double maxPos = log(MAX_FREQ);
	return exp(pos * (maxPos - minPos) + minPos);
}
static int convPairMatches(const FFTConvolver2x2 *a, const FFTConvolver2x2 *b)
{
	return a->_blockSize == b->_blockSize && a->_segCount == b->_segCount && a->_fftComplexSize == b->_fftComplexSize;
}
void MultimodalEqualizerAxisInterpolation(JamesDSPLib *jdsp, int interpolationMode, int operatingMode, double *freqAx, double *gaindB)
{
	/* Under the lock for the whole update: it rewrites the convolver's
	   segments and the IIR coefficients that the audio thread runs, and the
	   audio thread also rebuilds the convolver on a block size change. */
	/* The interpolators need frequencies strictly rising inside 0 to 24 kHz,
	   which the card always sends. In root mode any app can send anything:
	   NaN or out of order, they printed a complaint and built a NaN curve.
	   Such an update is refused and the current curve kept. */
	for (int i = 0; i < NUMPTS; i++)
		if (!(freqAx[i] > (i ? freqAx[i - 1] : 0.0) && freqAx[i] < 24000.0))
			return;
	jdsp_lock(jdsp);
	memcpy(jdsp->mEQ.freq + 1, freqAx, NUMPTS * sizeof(double));
	memcpy(jdsp->mEQ.gain + 1, gaindB, NUMPTS * sizeof(double));
	/* Written so a NaN gain lands on the low end. */
	for (int i = 1; i <= NUMPTS; i++)
		jdsp->mEQ.gain[i] = JDSP_HOLD(jdsp->mEQ.gain[i], -64.0, 64.0);
	jdsp->mEQ.freq[0] = 0.0;
	jdsp->mEQ.gain[0] = jdsp->mEQ.gain[1];
	jdsp->mEQ.freq[NUMPTS + 1] = 24000.0;
	jdsp->mEQ.gain[NUMPTS + 1] = jdsp->mEQ.gain[NUMPTS];
	if (!operatingMode)
	{
		float *eqFil;
		if (!interpolationMode)
		{
			pchip(&jdsp->mEQ.pch1, jdsp->mEQ.freq, jdsp->mEQ.gain, NUMPTS + 2, 1, 1);
			eqFil = InterpolatingEqMinimumPhase(&jdsp->mEQ.instance.coeffGen, (float)jdsp->fs, (void *)(&jdsp->mEQ.pch1));
		}
		else
		{
			makima(&jdsp->mEQ.pch2, jdsp->mEQ.freq, jdsp->mEQ.gain, NUMPTS + 2, 1, 1);
			eqFil = InterpolatingEqMinimumPhase(&jdsp->mEQ.instance.coeffGen, (float)jdsp->fs, (void *)(&jdsp->mEQ.pch2));
		}
		if (convPairMatches(&jdsp->mEQ.instance.convState, &jdsp->mEQ.conv))
			FFTConvolver2x2RefreshImpulseResponse(&jdsp->mEQ.instance.convState, &jdsp->mEQ.conv, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
		else
		{
			/* A pair that disagrees on its partition cannot be refreshed in
			   place (it would write past the live one's segments). */
			const unsigned int part = jdsp->convBlock;
			FFTConvolver2x2Free(&jdsp->mEQ.instance.convState);
			FFTConvolver2x2Free(&jdsp->mEQ.conv);
			FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.instance.convState, part, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
			FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.conv, part, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
		}
	}
	else
	{
		double *freq = jdsp->mEQ.freq + 1;
		double *gains = jdsp->mEQ.gain + 1;
		if (operatingMode == 1)
			jdsp->mEQ.order = 4;
		else if (operatingMode == 2)
			jdsp->mEQ.order = 6;
		else if (operatingMode == 3)
			jdsp->mEQ.order = 8;
		else if (operatingMode == 4)
			jdsp->mEQ.order = 10;
		else if (operatingMode == 5)
			jdsp->mEQ.order = 12;
		jdsp->mEQ.nSec = jdsp->mEQ.order >> 1;
		if (jdsp->mEQ.nSec > MAXSECTIONS)
		{
			jdsp->mEQ.order = MAXORDER;
			jdsp->mEQ.nSec = MAXSECTIONS;
		}
		/*double fs = 48000;
		double MIN_FREQ = 21;
		double MAX_FREQ = 20000;
		unsigned int nPts = 131072 / 2 + 1;
		double *dispFreq = (double *)malloc(nPts * sizeof(double));
		for (int i = 0; i < nPts; i++)
			dispFreq[i] = reverseProjectX(i / (double)(nPts - 1), MIN_FREQ, MAX_FREQ);
		double *cplxRe = (double *)malloc(nPts * sizeof(double));
		double *cplxIm = (double *)malloc(nPts * sizeof(double));
		for (int i = 0; i < nPts; i++)
		{
			cplxRe[i] = 1;
			cplxIm[i] = 0;
		}*/
		for (int i = 0; i < NUMPTS - 1; i++)
		{
			double dB = gains[i + 1] - gains[i];
			double designFreq;
			if (i)
				designFreq = (freq[i + 1] + freq[i]) * 0.5;
			else
				designFreq = freq[i];
			double overallGain = i == 0 ? gains[i] : 0.0;
			//HSHOResponse(jdsp->fs, designFreq, jdsp->mEQ.order, dB, overallGain, nPts, dispFreq, cplxRe, cplxIm);
			if (i == 0)
				jdsp->mEQ.sec[i] = HSHOSVF(jdsp->fs, designFreq, jdsp->mEQ.order, dB, overallGain, jdsp->mEQ.c1 + i * jdsp->mEQ.nSec, jdsp->mEQ.c2 + i * jdsp->mEQ.nSec, jdsp->mEQ.d0 + i * jdsp->mEQ.nSec, jdsp->mEQ.d1 + i * jdsp->mEQ.nSec, &jdsp->mEQ.overallGain);
			else
			{
				float dummy;
				jdsp->mEQ.sec[i] = HSHOSVF(jdsp->fs, designFreq, jdsp->mEQ.order, dB, overallGain, jdsp->mEQ.c1 + i * jdsp->mEQ.nSec, jdsp->mEQ.c2 + i * jdsp->mEQ.nSec, jdsp->mEQ.d0 + i * jdsp->mEQ.nSec, jdsp->mEQ.d1 + i * jdsp->mEQ.nSec, &dummy);
			}
			//printf("nSec: %d\n", jdsp->mEQ.sec[i]);
		}
	}
	jdsp->mEQ.operatingMode = operatingMode;
	jdsp->mEQ.currentInterpolationMode = interpolationMode;
	jdsp_unlock(jdsp);
}
void MultimodalEqualizerEnable(JamesDSPLib *jdsp, char enable)
{
	if (jdsp->equalizerForceRefresh)
	{
		/* Locked like the arbitrary EQ's refresh: this frees and reloads the
		   convolver the chain runs and the settings thread refreshes. */
		jdsp_lock(jdsp);
		float *eqFil;
		if (!jdsp->mEQ.currentInterpolationMode)
		{
			pchip(&jdsp->mEQ.pch1, jdsp->mEQ.freq, jdsp->mEQ.gain, NUMPTS + 2, 1, 1);
			eqFil = InterpolatingEqMinimumPhase(&jdsp->mEQ.instance.coeffGen, (float)jdsp->fs, (void *)(&jdsp->mEQ.pch1));
		}
		else
		{
			makima(&jdsp->mEQ.pch2, jdsp->mEQ.freq, jdsp->mEQ.gain, NUMPTS + 2, 1, 1);
			eqFil = InterpolatingEqMinimumPhase(&jdsp->mEQ.instance.coeffGen, (float)jdsp->fs, (void *)(&jdsp->mEQ.pch2));
		}
		const unsigned int part = jdsp->convBlock;
		FFTConvolver2x2Free(&jdsp->mEQ.instance.convState);
		FFTConvolver2x2Free(&jdsp->mEQ.conv);
		FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.instance.convState, part, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
		FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.conv, part, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
		jdsp->equalizerForceRefresh = 0;
		jdsp_unlock(jdsp);
	}
	else if (jdsp->mEQ.conv._blockSize != upper_power_of_two(jdsp->convBlock) || !convPairMatches(&jdsp->mEQ.instance.convState, &jdsp->mEQ.conv))
	{
		/* The callback size changed while this was off, or since it was last
		   built. The filter the convolvers hold is still the generator's
		   last design: no need to design it again. */
		jdsp_lock(jdsp);
		const float *eqFil = jdsp->mEQ.instance.coeffGen.impulseResponse;
		const unsigned int part = jdsp->convBlock;
		FFTConvolver2x2Free(&jdsp->mEQ.instance.convState);
		FFTConvolver2x2Free(&jdsp->mEQ.conv);
		FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.instance.convState, part, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
		FFTConvolver2x2LoadImpulseResponse(&jdsp->mEQ.conv, part, eqFil, eqFil, jdsp->mEQ.instance.filterLen);
		jdsp_unlock(jdsp);
	}
	if (enable)
		jdsp->equalizerEnabled = 1;
}
void MultimodalEqualizerDisable(JamesDSPLib *jdsp)
{
	jdsp->equalizerEnabled = 0;
}
/* One section of the cascade for one channel. Written once so that every
   path below runs exactly the same arithmetic as the others. */
#define EQ_STEP(x, c1, c2, d0, d1, z1, z2) \
	do { \
		float y = x - z1 - z2; \
		x = d0 * y + d1 * z1 + z2; \
		z2 = z2 + c2 * z1; \
		z1 = z1 + c1 * y; \
	} while (0)
/* Four consecutive sections run in step: sample t goes through all four before
   sample t+1 starts, which is the order the cascade always had, so the result
   is the same. The point is that the four recurrences are independent of one
   another and overlap in the CPU, and the state sits in registers. */
static void eqRunSections(MultimodalEQ *e, const int *k, int count, float *left, float *right, size_t n)
{
	if (count == 4)
	{
		const float c1a = e->c1[k[0]], c2a = e->c2[k[0]], d0a = e->d0[k[0]], d1a = e->d1[k[0]];
		const float c1b = e->c1[k[1]], c2b = e->c2[k[1]], d0b = e->d0[k[1]], d1b = e->d1[k[1]];
		const float c1c = e->c1[k[2]], c2c = e->c2[k[2]], d0c = e->d0[k[2]], d1c = e->d1[k[2]];
		const float c1d = e->c1[k[3]], c2d = e->c2[k[3]], d0d = e->d0[k[3]], d1d = e->d1[k[3]];
		float z1La = e->z1_AL[k[0]], z2La = e->z2_AL[k[0]], z1Ra = e->z1_AR[k[0]], z2Ra = e->z2_AR[k[0]];
		float z1Lb = e->z1_AL[k[1]], z2Lb = e->z2_AL[k[1]], z1Rb = e->z1_AR[k[1]], z2Rb = e->z2_AR[k[1]];
		float z1Lc = e->z1_AL[k[2]], z2Lc = e->z2_AL[k[2]], z1Rc = e->z1_AR[k[2]], z2Rc = e->z2_AR[k[2]];
		float z1Ld = e->z1_AL[k[3]], z2Ld = e->z2_AL[k[3]], z1Rd = e->z1_AR[k[3]], z2Rd = e->z2_AR[k[3]];
		for (size_t smp = 0; smp < n; smp++)
		{
			float x1 = left[smp];
			float x2 = right[smp];
			EQ_STEP(x1, c1a, c2a, d0a, d1a, z1La, z2La);
			EQ_STEP(x2, c1a, c2a, d0a, d1a, z1Ra, z2Ra);
			EQ_STEP(x1, c1b, c2b, d0b, d1b, z1Lb, z2Lb);
			EQ_STEP(x2, c1b, c2b, d0b, d1b, z1Rb, z2Rb);
			EQ_STEP(x1, c1c, c2c, d0c, d1c, z1Lc, z2Lc);
			EQ_STEP(x2, c1c, c2c, d0c, d1c, z1Rc, z2Rc);
			EQ_STEP(x1, c1d, c2d, d0d, d1d, z1Ld, z2Ld);
			EQ_STEP(x2, c1d, c2d, d0d, d1d, z1Rd, z2Rd);
			left[smp] = x1;
			right[smp] = x2;
		}
		e->z1_AL[k[0]] = z1La; e->z2_AL[k[0]] = z2La; e->z1_AR[k[0]] = z1Ra; e->z2_AR[k[0]] = z2Ra;
		e->z1_AL[k[1]] = z1Lb; e->z2_AL[k[1]] = z2Lb; e->z1_AR[k[1]] = z1Rb; e->z2_AR[k[1]] = z2Rb;
		e->z1_AL[k[2]] = z1Lc; e->z2_AL[k[2]] = z2Lc; e->z1_AR[k[2]] = z1Rc; e->z2_AR[k[2]] = z2Rc;
		e->z1_AL[k[3]] = z1Ld; e->z2_AL[k[3]] = z2Ld; e->z1_AR[k[3]] = z1Rd; e->z2_AR[k[3]] = z2Rd;
		return;
	}
	for (int q = 0; q < count; q++)
	{
		const int s = k[q];
		const float c1 = e->c1[s], c2 = e->c2[s], d0 = e->d0[s], d1 = e->d1[s];
		float z1L = e->z1_AL[s], z2L = e->z2_AL[s], z1R = e->z1_AR[s], z2R = e->z2_AR[s];
		for (size_t smp = 0; smp < n; smp++)
		{
			float x1 = left[smp];
			float x2 = right[smp];
			EQ_STEP(x1, c1, c2, d0, d1, z1L, z2L);
			EQ_STEP(x2, c1, c2, d0, d1, z1R, z2R);
			left[smp] = x1;
			right[smp] = x2;
		}
		e->z1_AL[s] = z1L; e->z2_AL[s] = z2L; e->z1_AR[s] = z1R; e->z2_AR[s] = z2R;
	}
}
void MultimodalEqualizerProcess(JamesDSPLib *jdsp, size_t n)
{
	if (!jdsp->mEQ.operatingMode)
		FFTConvolver2x2Process(&jdsp->mEQ.conv, jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], jdsp->tmpBuffer[0], jdsp->tmpBuffer[1], (unsigned int)n);
	else
	{
		float *left = jdsp->tmpBuffer[0];
		float *right = jdsp->tmpBuffer[1];
		/* The sections that are in use, in cascade order. */
		int active[(NUMPTS - 1) * MAXSECTIONS];
		int count = 0;
		for (int i = 0; i < NUMPTS - 1; i++)
			for (char j = 0; j < jdsp->mEQ.sec[i]; j++)
				active[count++] = i * jdsp->mEQ.nSec + j;
		int done = 0;
		for (; count - done >= 4; done += 4)
			eqRunSections(&jdsp->mEQ, active + done, 4, left, right, n);
		if (done < count)
			eqRunSections(&jdsp->mEQ, active + done, count - done, left, right, n);
		const float overallGain = jdsp->mEQ.overallGain;
		for (size_t smp = 0; smp < n; smp++)
		{
			left[smp] = left[smp] * overallGain;
			right[smp] = right[smp] * overallGain;
		}
	}
}
