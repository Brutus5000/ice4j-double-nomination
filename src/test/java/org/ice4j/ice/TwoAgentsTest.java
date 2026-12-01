package org.ice4j.ice;

import static org.ice4j.ice.TwoHostAddresses.createComponent;
import static org.ice4j.ice.TwoHostAddresses.signal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Two ice4j agents in one JVM, connected over real UDP with real connectivity checks, each with an IPv4 and an IPv6
 * host candidate of the same priority (see {@link EqualPriorityPairsTest} for the defects).
 *
 * <ul>
 *   <li>{@link #withoutInterference} runs ICE as is, many times, and counts how often the defects meet.
 *   <li>{@link #whenTheOtherPairIsNominatedFirst} forces the order of events seen on CI, with a pair listener that
 *       only delays ice4j's threads and changes no state.
 * </ul>
 */
class TwoAgentsTest {

    private static final long TIMEOUT_SECONDS = 10;

    /** How long the controlled agent runs before the controlling agent starts ({@code -Dice4j.headStartMillis}). */
    private static final long HEAD_START_MILLIS = Long.getLong("ice4j.headStartMillis", 100);

    /** Per run: microseconds between the controlling agent's two PAIR_VALIDATED events. The race needs a small gap. */
    private static final List<Long> VALIDATION_GAPS_MICROS = java.util.Collections.synchronizedList(new ArrayList<>());

    private final List<Agent> agents = new ArrayList<>();

    @BeforeAll
    static void configureIce4j() throws Exception {
        TwoHostAddresses.configure();
    }

    @AfterEach
    void free() {
        TwoHostAddresses.freeAll(agents);
    }

    /**
     * Unforced: repeats ICE between two agents ({@code -Dice4j.iterations}, default 200) and counts the runs in which
     * the controlling agent nominated two pairs, its component socket did not use its selected pair, or the two
     * agents selected different pairs.
     */
    @Test
    void withoutInterference() throws Exception {
        int iterations = Integer.getInteger("ice4j.iterations", 200);
        List<String> broken = new ArrayList<>();
        for (int i = 1; i <= iterations; i++) {
            Outcome outcome = connect(null, HEAD_START_MILLIS);
            if (!outcome.problems().isEmpty()) {
                broken.add("run " + i + ": " + outcome);
            }
            TwoHostAddresses.freeAll(agents);
        }
        System.out.println(broken.size() + " of " + iterations + " runs broken");
        List<Long> gaps = new ArrayList<>(VALIDATION_GAPS_MICROS);
        java.util.Collections.sort(gaps);
        if (!gaps.isEmpty()) {
            System.out.println("runs with both pairs validated: " + gaps.size() + "; gap between the validations in us:"
                    + " min " + gaps.get(0) + ", 1% " + gaps.get(gaps.size() / 100) + ", 10% "
                    + gaps.get(gaps.size() / 10) + ", median " + gaps.get(gaps.size() / 2) + "; under 100 us: "
                    + gaps.stream().filter(g -> g < 100).count());
        }
        broken.forEach(System.out::println);
        assertTrue(
                broken.isEmpty(), broken.size() + " of " + iterations + " runs broken:\n" + String.join("\n", broken));
    }

    /**
     * Forced: the pair validated first (in the valid list) is nominated only after the other pair (not in the list),
     * as in the CI log, where the IPv6 pair was validated first and the IPv4 pair nominated first. The other pair's
     * confirmation is held until a pair is selected, so the first pair's confirmation wins, also as on CI.
     */
    @Test
    void whenTheOtherPairIsNominatedFirst() throws Exception {
        Interleaver interleaver = new Interleaver();
        Outcome outcome = connect(interleaver, 0);
        assertTrue(interleaver.forced(), "could not force the order of events: " + outcome);
        assertTrue(outcome.problems().isEmpty(), outcome.toString());
    }

    /** What one ICE run between two agents ended with. */
    private record Outcome(
            List<String> nominated,
            String selected,
            String peerSelected,
            SocketAddress componentSocket,
            SocketAddress selectedSocket) {

        List<String> problems() {
            List<String> problems = new ArrayList<>();
            if (nominated.size() > 1) {
                problems.add("the controlling agent nominated " + nominated.size() + " pairs");
            }
            if (!selectedSocket.equals(componentSocket)) {
                problems.add("the component socket does not use the selected pair");
            }
            if (!selected.equals(peerSelected)) {
                problems.add("the agents selected different pairs");
            }
            return problems;
        }

        @Override
        public String toString() {
            return String.join("; ", problems())
                    + "\n  nominated by the controlling agent: " + nominated
                    + "\n  selected by the controlling agent: " + selected
                    + "\n  selected by the controlled agent:  " + peerSelected + " (reversed)"
                    + "\n  controlling component socket sends from: " + componentSocket;
        }
    }

    /**
     * Runs ICE between a controlling and a controlled agent. {@code interference}, if given, is registered on the
     * controlling agent's stream before ICE starts, so before ice4j's DefaultNominator and ComponentSocket.
     */
    private Outcome connect(Interleaver interference, long headStartMillis) throws Exception {
        Agent controlling = new Agent();
        controlling.setControlling(true);
        Agent controlled = new Agent();
        controlled.setControlling(false);
        agents.add(controlling);
        agents.add(controlled);
        IceMediaStream controllingStream = controlling.createMediaStream("data");
        IceMediaStream controlledStream = controlled.createMediaStream("data");

        Map<String, Boolean> nominated = new ConcurrentHashMap<>();
        List<Long> validatedAt = java.util.Collections.synchronizedList(new ArrayList<>());
        controllingStream.addPairChangeListener(event -> {
            if (IceMediaStream.PROPERTY_PAIR_NOMINATED.equals(event.getPropertyName())) {
                nominated.put(((CandidatePair) event.getSource()).toShortString(), true);
            } else if (IceMediaStream.PROPERTY_PAIR_VALIDATED.equals(event.getPropertyName())) {
                validatedAt.add(System.nanoTime());
            }
        });
        if (interference != null) {
            controllingStream.addPairChangeListener(interference);
        }

        Component controllingComponent = createComponent(controlling, controllingStream, 6100);
        Component controlledComponent = createComponent(controlled, controlledStream, 6600);
        if (interference != null) {
            interference.component = controllingComponent;
        }
        signal(controlling, controllingComponent, controlledComponent);
        signal(controlled, controlledComponent, controllingComponent);

        CompletableFuture<IceProcessingState> controllingDone = whenDone(controlling);
        CompletableFuture<IceProcessingState> controlledDone = whenDone(controlled);
        // The controlled agent may start first, as when signalling reaches the adapters at different times. Its checks
        // then arrive before the controlling agent runs, and ice4j queues them and fires triggered checks for all of
        // them at once when it starts (Agent.java, preDiscoveredPairsQueue), instead of one check every Ta (20 ms).
        controlled.startConnectivityEstablishment();
        Thread.sleep(headStartMillis);
        controlling.startConnectivityEstablishment();
        assertEquals(IceProcessingState.COMPLETED, controllingDone.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(IceProcessingState.COMPLETED, controlledDone.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        if (validatedAt.size() >= 2) {
            VALIDATION_GAPS_MICROS.add(Math.abs(validatedAt.get(1) - validatedAt.get(0)) / 1000);
        }
        CandidatePair selected = controllingComponent.getSelectedPair();
        CandidatePair peerSelected = controlledComponent.getSelectedPair();
        return new Outcome(
                List.copyOf(nominated.keySet()),
                selected.getLocalCandidate().getTransportAddress() + " -> "
                        + selected.getRemoteCandidate().getTransportAddress(),
                peerSelected.getRemoteCandidate().getTransportAddress() + " -> "
                        + peerSelected.getLocalCandidate().getTransportAddress(),
                controllingComponent.getComponentSocket().getLocalSocketAddress(),
                ((HostCandidate) selected.getLocalCandidate())
                        .getCandidateIceSocketWrapper()
                        .getLocalSocketAddress());
    }

    private static CompletableFuture<IceProcessingState> whenDone(Agent agent) {
        CompletableFuture<IceProcessingState> done = new CompletableFuture<>();
        agent.addStateChangeListener(event -> {
            if (Agent.PROPERTY_ICE_PROCESSING_STATE.equals(event.getPropertyName())) {
                IceProcessingState state = (IceProcessingState) event.getNewValue();
                if (state == IceProcessingState.COMPLETED || state == IceProcessingState.FAILED) {
                    done.complete(state);
                }
            }
        });
        return done;
    }

    /**
     * Runs on the controlling agent's pair events before DefaultNominator and ComponentSocket, on the ice4j thread
     * that fires them. It only waits; it changes no ice4j state.
     */
    private static final class Interleaver implements PropertyChangeListener {

        volatile Component component;
        private final Map<CandidatePair, Integer> nominationEvents = new ConcurrentHashMap<>();
        private final CountDownLatch otherPairNominated = new CountDownLatch(1);
        private CandidatePair firstValidated;
        private volatile boolean heldFirstNomination;

        /** Whether the pair validated first was nominated only after the other pair. */
        boolean forced() {
            return heldFirstNomination;
        }

        @Override
        public void propertyChange(PropertyChangeEvent event) {
            if (!(event.getSource() instanceof CandidatePair pair)) {
                return;
            }
            switch (event.getPropertyName()) {
                case IceMediaStream.PROPERTY_PAIR_VALIDATED -> onValidated(pair);
                case IceMediaStream.PROPERTY_PAIR_NOMINATED -> onNominated(pair);
                default -> {}
            }
        }

        /** Holds back DefaultNominator for the pair validated first, until the other pair has been nominated. */
        private void onValidated(CandidatePair pair) {
            synchronized (this) {
                if (firstValidated != null) {
                    return;
                }
                firstValidated = pair;
            }
            try {
                heldFirstNomination = otherPairNominated.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * The controlling agent fires PAIR_NOMINATED twice per pair: in {@code Agent.nominate}, and again in
         * {@code Agent.nominationConfirmed}. The other pair's second event is its confirmation; it is held until a
         * pair has been selected.
         */
        private void onNominated(CandidatePair pair) {
            int events = nominationEvents.merge(pair, 1, Integer::sum);
            CandidatePair first;
            synchronized (this) {
                first = firstValidated;
            }
            if (first == null || pair == first) {
                return;
            }
            if (events == 1) {
                otherPairNominated.countDown();
            } else if (events == 2) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                try {
                    while (component.getSelectedPair() == null && System.nanoTime() < deadline) {
                        Thread.sleep(1);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
