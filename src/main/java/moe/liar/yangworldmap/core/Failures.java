package moe.liar.yangworldmap.core;

import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Pure-Java helpers for presenting asynchronous failures. */
public final class Failures {
    private Failures() {}

    /** Strips the wrappers added by futures so callers see the failure that actually happened. */
    public static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** The underlying failure's own message, without the wrapper's exception class prefix; empty when absent. */
    public static String message(Throwable error) {
        Throwable cause = unwrap(error);
        return cause == null ? "" : Objects.toString(cause.getMessage(), "");
    }
}
