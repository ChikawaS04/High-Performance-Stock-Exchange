package soak;

import model.Side;
import org.junit.jupiter.api.Test;
import participant.Bots;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatusCheckTest {

    private static final String PREFIX = "[bots-background] INFO participant.ParticipantSimMain - ";

    private static String line(String bot, long pos, long seq) {
        return PREFIX + "STATUS " + bot + " phase=LIVE session=OPEN position=" + pos + " limit=1500 open=0 refused=0"
                + " sentNew=4 sentCancel=0 reconnects=0 venueRefused=0 backoff=none lastSeq=" + seq;
    }

    @Test
    void theLastStatusLineOfEachBotWins() {
        Map<Bots.Owner, StatusCheck.Status> m = StatusCheck.lastStatus(List.of(
                line("TREND", -200, 729), "noise", line("TREND", -1500, 4000), line("MAKER", 30, 4001),
                PREFIX + "STATUS NOISE status unavailable"));
        assertEquals(new StatusCheck.Status(-1500, 4000), m.get(Bots.Owner.TREND));
        assertEquals(new StatusCheck.Status(30, 4001), m.get(Bots.Owner.MAKER));
        assertNull(m.get(Bots.Owner.NOISE));
    }

    /** P22-6: gate refusals and the NEWs and CANCELs sent, from the last line, with the line count. */
    @Test
    void activityTakesTheRunningTotalsOfTheLastLineAndCountsTheLines() {
        String first = PREFIX + "STATUS MAKER phase=LIVE session=OPEN position=10 limit=17000 open=90 refused=0"
                + " sentNew=300 sentCancel=210 reconnects=0 venueRefused=0 backoff=none lastSeq=900";
        String second = PREFIX + "STATUS MAKER phase=LIVE session=OPEN position=20 limit=17000 open=90 refused=2"
                + " sentNew=620 sentCancel=530 reconnects=0 venueRefused=0 backoff=none lastSeq=1900";
        Map<Bots.Owner, StatusCheck.Activity> m = StatusCheck.activity(List.of(
                first, "noise", line("TREND", -200, 729), second, PREFIX + "STATUS NOISE status unavailable"));
        assertEquals(new StatusCheck.Activity(2, 620, 530, 2), m.get(Bots.Owner.MAKER));
        assertEquals(310.0, m.get(Bots.Owner.MAKER).perLine(620));
        assertEquals(new StatusCheck.Activity(0, 4, 0, 1), m.get(Bots.Owner.TREND));
        assertNull(m.get(Bots.Owner.NOISE));
        assertEquals(0.0, new StatusCheck.Activity(0, 0, 0, 0).perLine(5));
    }

    @Test
    void theTapeIsComparedAsOfTheSeqTheStatusReports() {
        TapePositions tape = new TapePositions();
        long trend = Bots.Owner.TREND.base() + 1;
        long maker = Bots.Owner.MAKER.base() + 1;
        tape.onFill(10, 1, 50, Side.SELL, trend, maker);
        tape.onFill(20, 2, 50, Side.SELL, trend, maker);   // after the STATUS: not counted
        List<StatusCheck.Row> rows = StatusCheck.compare(EnumSet.of(Bots.Owner.MAKER, Bots.Owner.TREND),
                Map.of(Bots.Owner.MAKER, new StatusCheck.Status(50, 15), Bots.Owner.TREND, new StatusCheck.Status(-50, 15)),
                tape);
        assertTrue(StatusCheck.allMatch(rows));
    }

    @Test
    void aMismatchOrAMissingBotFailsTheCheck() {
        TapePositions tape = new TapePositions();
        tape.onFill(10, 1, 50, Side.SELL, Bots.Owner.TREND.base() + 1, Bots.Owner.MAKER.base() + 1);
        List<StatusCheck.Row> wrong = StatusCheck.compare(EnumSet.of(Bots.Owner.TREND),
                Map.of(Bots.Owner.TREND, new StatusCheck.Status(-40, 10)), tape);
        assertFalse(StatusCheck.allMatch(wrong));
        List<StatusCheck.Row> missing = StatusCheck.compare(EnumSet.of(Bots.Owner.TREND), Map.of(), tape);
        assertFalse(missing.get(0).matches());
        assertFalse(StatusCheck.allMatch(List.of()));
    }
}
