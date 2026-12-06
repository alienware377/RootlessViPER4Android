package com.alienware377.viper4android.voiceaddon;

import java.util.Arrays;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * One parsed and optimised model, shared by every {@link GtcrnSession} opened from the same
 * bytes. A session holds no per-stream state of its own here (each {@link GtcrnSession} keeps its
 * caches and tensors), and ONNX Runtime allows concurrent runs on one session, so the two
 * channels of a stage can use one and the model is only built once.
 *
 * Counted by use: the last release closes the session.
 */
final class SharedModel {
    private static SharedModel current;

    private final byte[] model;
    private final OrtSession session;
    /** Guarded by the class lock, like {@link #current}. */
    private int users;

    private SharedModel(byte[] model, OrtSession session) {
        this.model = model;
        this.session = session;
    }

    /** The model's session, built if nothing open uses these bytes. Pair with {@link #release}. */
    static synchronized SharedModel acquire(byte[] model) throws OrtException {
        SharedModel shared = current;
        if (shared == null || shared.users == 0 || !Arrays.equals(shared.model, model)) {
            shared = new SharedModel(model, create(model));
            current = shared;
        }
        shared.users++;
        return shared;
    }

    OrtSession session() {
        return session;
    }

    void release() {
        synchronized (SharedModel.class) {
            if (--users > 0) return;
            if (current == this) current = null;
        }
        try {
            session.close();
        } catch (OrtException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static OrtSession create(byte[] model) throws OrtException {
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            return OrtEnvironment.getEnvironment().createSession(model, options);
        }
    }
}
