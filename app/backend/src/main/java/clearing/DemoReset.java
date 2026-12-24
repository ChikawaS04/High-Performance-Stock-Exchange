package clearing;

/**
 * What the nightly reset gives CREDO Demo to start the next date with (P24-7a-2, D3).
 *
 * @param cash     in units of $0.0001
 * @param symbol   the session symbol
 * @param position shares of it; any other symbol goes to zero
 */
public record DemoReset(long cash, String symbol, long position) {

    /** CREDO Demo, as V15 made it. */
    public static final long PARTICIPANT_ID = 2L;
}
