package codec;

import org.agrona.concurrent.UnsafeBuffer;

/**
 * Turns an encoded journal message into the one a schema version 1 build wrote (P24-3): the same bytes at the
 * same offsets, a shorter block and version 1 in the header. Session commands only change their version.
 */
public final class LegacyMessages {

    private LegacyMessages() { }

    /** Rewrites the message at {@code offset}; returns its version 1 length, header included. */
    public static int toVersion1(UnsafeBuffer buffer, int offset, int length) {
        MessageHeaderDecoder header = new MessageHeaderDecoder().wrap(buffer, offset);
        int block = switch (header.templateId()) {
            case NewOrderCommandDecoder.TEMPLATE_ID -> 51;
            case CancelOrderCommandDecoder.TEMPLATE_ID -> 32;
            case ExecutionEventMessageDecoder.TEMPLATE_ID -> 104;
            default -> header.blockLength();
        };
        new MessageHeaderEncoder().wrap(buffer, offset).blockLength(block).version(1);
        return MessageHeaderEncoder.ENCODED_LENGTH + block;
    }
}
