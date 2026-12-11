package event;

import com.lmax.disruptor.EventFactory;

/** Pre-allocates empty {@link L3Event} slots for the L3 ring (P23-1). The one L3 file that touches com.lmax. */
public final class L3EventFactory implements EventFactory<L3Event> {

    @Override
    public L3Event newInstance() {
        return new L3Event();
    }
}
