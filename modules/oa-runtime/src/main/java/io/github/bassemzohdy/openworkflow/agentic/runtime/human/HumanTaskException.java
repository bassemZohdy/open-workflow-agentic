package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

/** A human task request that was not carried out. The message is written for the caller and names no private fact. */
public final class HumanTaskException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Why, in the terms the caller can act on. */
    public enum Reason {
        /** The request itself is not valid. */
        INVALID,
        /** There is no such task for this caller. */
        NOT_FOUND,
        /** The caller may not do this. */
        DENIED,
        /** The task, its wait or an earlier request with this id does not fit the request. Nothing was changed. */
        CONFLICT,
        /** It could not be done or confirmed now. Repeating the same request is safe. */
        UNAVAILABLE
    }

    private final Reason reason;

    HumanTaskException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    HumanTaskException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
