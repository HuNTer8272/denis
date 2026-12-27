package denis.protocol;

/** The client sent bytes that are not valid RESP; the connection is closed after the error reply. */
public final class ProtocolException extends Exception {
    private static final long serialVersionUID = 1L;

    public ProtocolException(String message) {
        super(message, null, false, false);
    }
}
