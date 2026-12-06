package me.timschneeberger.rootlessjamesdsp.utils.extensions

import android.media.audiofx.AudioEffect
import android.media.audiofx.AudioEffectHidden
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.ceil


object AudioEffectExtensions {
    fun AudioEffectHidden?.setParameterCharArray(parameter: Int, value: String): Int {
        this ?: return AudioEffect.ERROR_NO_INIT

        var result = value.toByteArray(Charset.forName("US-ASCII"))
        if (result.size < 256) {
            val zeroPad = 256 - result.size
            result += ByteArray(zeroPad)
        }
        return safeAccess { this.setParameter(parameter, result) }
    }

    /**
     * Sends text in parts, then commits it. With [largeSliceParameter] the parts
     * are up to 16 KB and travel under that id, which only a module that
     * announces it (engine v9) knows; without it they are the 256-byte parts
     * every module takes. The geometry header is the same either way, so the
     * module sizes its buffer the same way.
     */
    fun AudioEffectHidden?.setParameterCharBuffer(
        parameterSend: Int,
        parameterCommit: Int,
        string: String,
        largeSliceParameter: Int? = null,
    ): Int {
        this ?: return AudioEffect.ERROR_NO_INIT

        val partitionCount = ceil(string.length.toDouble() / MAX_CHAR_PARTITION_SIZE).toInt()

        // Send buffer info for module to allocate memory
        setParameterIntArray(PARAM_CHAR_BUFFER_INFO, intArrayOf(partitionCount, MAX_CHAR_PARTITION_SIZE))

        if (largeSliceParameter != null) {
            EffectPayloads.forEachLargeTextSlice(string) { part ->
                safeAccess { this.setParameter(largeSliceParameter, part) }
            }
        } else {
            for (i in 0 until partitionCount)
                setParameterCharArray(
                    parameterSend,
                    string.substring(
                        MAX_CHAR_PARTITION_SIZE * i,
                        (MAX_CHAR_PARTITION_SIZE * i + MAX_CHAR_PARTITION_SIZE).coerceAtMost(string.length)
                    )
                )
        }

        // Commit buffer
        return safeAccess { this.setParameter(parameterCommit, 1.toShort()) }
    }

    /**
     * Sends a float payload in 4096-float parts: a geometry header, the parts,
     * then a commit. The convolver uses the default header id and layout; the
     * Binaural upmix's head set has its own ids, so [infoParameter] and [info]
     * replace them.
     */
    fun AudioEffectHidden?.setParameterImpulseResponseBuffer(
        parameterSend: Int,
        parameterCommit: Int,
        impulseResponse: FloatArray,
        channels: Int,
        infoParameter: Int = PARAM_FLOAT_BUFFER_INFO,
        info: IntArray? = null,
    ) : Int {
        this ?: return AudioEffect.ERROR_NO_INIT

        val frames = impulseResponse.size
        val partitionCount = ceil(frames.toDouble() / MAX_IR_PARTITION_SIZE).toInt()

        // Send buffer info for module to allocate memory
        setParameterIntArray(infoParameter, info ?: intArrayOf(frames, channels, 0, partitionCount))

        // Zero padded parts of one reused buffer: the call copies it out
        // before it returns, so there is no copy of the whole response.
        EffectPayloads.forEachFloatSlice(impulseResponse) { part ->
            safeAccess { this.setParameter(parameterSend, part) }
        }

        // Commit buffer
        return safeAccess { this.setParameter(parameterCommit, 1.toShort()) }
    }

    fun AudioEffectHidden?.setParameterFloatArray(parameter: Int, value: FloatArray): Int {
        this ?: return AudioEffect.ERROR_NO_INIT

        val result = ByteArray(value.size * 4)
        val byteDataBuffer = ByteBuffer.wrap(result)
        byteDataBuffer.order(ByteOrder.nativeOrder())
        for (i in value.indices)
            byteDataBuffer.putFloat(value[i])

        return safeAccess { this.setParameter(parameter, result) }
    }

    fun AudioEffectHidden?.setParameterIntArray(parameter: Int, value: IntArray): Int {
        this ?: return AudioEffect.ERROR_NO_INIT

        val result = ByteArray(value.size * 4)
        val byteDataBuffer = ByteBuffer.wrap(result)
        byteDataBuffer.order(ByteOrder.nativeOrder())
        for (i in value.indices)
            byteDataBuffer.putInt(value[i])

        return safeAccess { this.setParameter(parameter, result) }
    }

    fun AudioEffectHidden?.setParameter(param: ByteArray, value: ByteArray): Int {
        this ?: return AudioEffect.ERROR_NO_INIT
        return safeAccess { this.setParameter(param, value) }
    }

    fun AudioEffectHidden?.setParameter(param: Int, value: Int): Int {
        this ?: return AudioEffect.ERROR_NO_INIT
        return safeAccess { this.setParameter(param, value) }
    }

    fun AudioEffectHidden?.setParameter(param: Int, value: ByteArray): Int {
        this ?: return AudioEffect.ERROR_NO_INIT
        return safeAccess { this.setParameter(param, value) }
    }

    fun AudioEffectHidden?.setParameter(param: Int, value: Short): Int {
        this ?: return AudioEffect.ERROR_NO_INIT
        return safeAccess { this.setParameter(param, value) }
    }

    fun AudioEffectHidden?.getParameterInt(parameter: Int): Int? {
        this ?: return null

        val bytes = ByteArray(4)
        val ret = safeAccess { this.getParameter(parameter, bytes) }
        if(ret < 0) {
            Timber.e("getParameterInt: failed to get parameter $parameter; error code: $ret")
            return null
        }
        return ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).int
    }

    private fun safeAccess(onTry: () -> Int): Int {
        return try { onTry.invoke() } catch (ex: IllegalStateException) {
            Timber.e("AudioEffect is in invalid state")
            Timber.d(ex)
            AudioEffect.ERROR_NO_INIT
        }
    }

    private const val MAX_CHAR_PARTITION_SIZE = 256
    private const val MAX_IR_PARTITION_SIZE = 4096
    private const val PARAM_CHAR_BUFFER_INFO = 8888
    private const val PARAM_FLOAT_BUFFER_INFO = 9999
}