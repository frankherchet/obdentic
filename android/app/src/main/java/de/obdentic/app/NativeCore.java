package de.obdentic.app;

public final class NativeCore {
    static { System.loadLibrary("obdentic_mobile"); }
    private NativeCore() {}
    public interface Exchange {
        String exchange(String command, long timeoutMs) throws Exception;
        /** REQ-040.4: atomically return {@code "U"} + frames that arrived outside a request without sending, or
         *  send and return {@code "R"} + the response. Links that never buffer such frames keep this default. */
        default String tryExchange(String command, long timeoutMs) throws Exception { return "R" + exchange(command, timeoutMs); }
    }
    public static native long create(Exchange exchange);
    public static native String execute(long handle, String action, String argument);
    /** Cancels the running assistant diagnosis without waiting for the session owner (REQ-041.6). */
    public static native void cancel(long handle);
    public static native void destroy(long handle);
}
