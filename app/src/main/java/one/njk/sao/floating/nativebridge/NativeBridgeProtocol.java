package one.njk.sao.floating.nativebridge;

/** Identifies hooks actually loaded in the host, independently of an updated APK on disk. */
final class NativeBridgeProtocol {
    static final int REVISION = 16;
    /** Fallback transport for hosts that cannot resolve SAO's exported service. */
    static final String INSERT = "one.njk.sao.floating.NATIVE_INSERT";
    static final String INSERT_RESULT = "one.njk.sao.floating.NATIVE_INSERT_RESULT";
    private NativeBridgeProtocol() { }
}
