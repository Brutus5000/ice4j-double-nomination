package org.ice4j.ice;

import static org.ice4j.ice.TwoHostAddresses.createComponent;
import static org.ice4j.ice.TwoHostAddresses.signal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two ice4j agents in one JVM, connected over real UDP with real connectivity checks, each with an IPv4 and an IPv6
 * host candidate of the same priority (see {@link EqualPriorityPairsTest} for the defects). The tests count the
 * candidate pairs the controlling agent nominated (PROPERTY_PAIR_NOMINATED events from {@code Agent.nominate}). The
 * forced test also reports the pairs on which it sent USE-CANDIDATE, taken from ice4j's DEBUG line "Add USE-CANDIDATE
 * in check for: ...": a second nominated pair's triggered check is dropped if a pair is selected before it is sent
 * ({@code CheckList.handleNominationConfirmed}), so a second USE-CANDIDATE depends on timing.
 *
 * <ul>
 *   <li>{@link #withoutInterference} runs ICE as is, many times.
 *   <li>{@link #whenThePairMissingFromTheValidListIsNominatedFirst} forces the order of events that leads to the
 *       second nomination, with a pair listener that only delays an ice4j thread and changes no state.
 * </ul>
 */
class TwoAgentsTest {

    private static final long TIMEOUT_SECONDS = 10;

    /** How long the controlled agent runs before the controlling agent starts ({@code -Dice4j.headStartMillis}). */
    private static final long HEAD_START_MILLIS = Long.getLong("ice4j.headStartMillis", 100);

    private static final UseCandidateLog USE_CANDIDATE_LOG = new UseCandidateLog();

    private final List<Agent> agents = new ArrayList<>();

    @BeforeAll
    static void configureIce4j() throws Exception {
        TwoHostAddresses.configure();
    }

    @BeforeEach
    @AfterEach
    void free() {
        TwoHostAddresses.freeAll(agents);
    }

    /**
     * Unforced: repeats ICE between two agents ({@code -Dice4j.iterations}, default 200) and lists the runs in which
     * the controlling agent nominated more than one pair.
     */
    @Test
    void withoutInterference() throws Exception {
        // No USE-CANDIDATE capture here: it turns on DEBUG logging in ConnectivityCheckClient, on the very threads
        // whose timing decides the race, and with it the double nomination stopped showing up (0 in 6,000 runs).
        USE_CANDIDATE_LOG.uninstall();
        int iterations = Integer.getInteger("ice4j.iterations", 200);
        List<String> broken = new ArrayList<>();
        List<Long> gaps = new ArrayList<>();
        for (int i = 1; i <= iterations; i++) {
            Outcome outcome = connect(null, HEAD_START_MILLIS);
            if (outcome.validationGapMicros() >= 0) {
                gaps.add(outcome.validationGapMicros());
            }
            if (outcome.nominatedPairs().size() > 1) {
                broken.add("run " + i + ": " + outcome);
            }
            TwoHostAddresses.freeAll(agents);
        }
        System.out.println(broken.size() + " of " + iterations + " runs broken");
        Collections.sort(gaps);
        if (!gaps.isEmpty()) {
            System.out.println("runs with both pairs validated: " + gaps.size() + "; gap between the validations in us:"
                    + " min " + gaps.get(0) + ", 1% " + gaps.get(gaps.size() / 100) + ", 10% "
                    + gaps.get(gaps.size() / 10) + ", median " + gaps.get(gaps.size() / 2) + "; under 100 us: "
                    + gaps.stream().filter(g -> g < 100).count());
        }
        broken.forEach(System.out::println);
        assertTrue(broken.isEmpty(), broken.size() + " of " + iterations + " runs broken:\n" + String.join("\n", broken));
    }

    /**
     * Forced: the pair validated first (which is in the valid list) is nominated only after the other pair (which is
     * not). Without the listener this order depends on thread scheduling.
     */
    @Test
    void whenThePairMissingFromTheValidListIsNominatedFirst() throws Exception {
        USE_CANDIDATE_LOG.install();
        Interleaver interleaver = new Interleaver();
        Outcome outcome = connect(interleaver, 0);
        assertTrue(interleaver.forced(), "could not force the order of events: " + outcome);
        System.out.println(outcome);
        assertEquals(1, outcome.nominatedPairs().size(), outcome.toString());
    }

    /** What one ICE run between two agents ended with. */
    private record Outcome(Set<String> nominatedPairs, Set<String> useCandidatePairs, long validationGapMicros) {

        @Override
        public String toString() {
            String nominated = "the controlling agent nominated " + nominatedPairs.size() + " pairs: " + nominatedPairs;
            return USE_CANDIDATE_LOG.installed()
                    ? nominated + "\n  and sent USE-CANDIDATE on " + useCandidatePairs.size() + ": " + useCandidatePairs
                    : nominated;
        }
    }

    /**
     * Runs ICE between a controlling and a controlled agent until both complete. {@code interference}, if given, is
     * registered on the controlling agent's stream before ICE starts, so before ice4j's DefaultNominator.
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

        List<Long> validatedAt = Collections.synchronizedList(new ArrayList<>());
        Set<String> nominated = ConcurrentHashMap.newKeySet();
        controllingStream.addPairChangeListener(event -> {
            if (IceMediaStream.PROPERTY_PAIR_VALIDATED.equals(event.getPropertyName())) {
                validatedAt.add(System.nanoTime());
            } else if (IceMediaStream.PROPERTY_PAIR_NOMINATED.equals(event.getPropertyName())) {
                nominated.add(((CandidatePair) event.getSource()).toShortString());
            }
        });
        if (interference != null) {
            controllingStream.addPairChangeListener(interference);
        }

        Component controllingComponent = createComponent(controlling, controllingStream, 6100);
        Component controlledComponent = createComponent(controlled, controlledStream, 6600);
        signal(controlling, controllingComponent, controlledComponent);
        signal(controlled, controlledComponent, controllingComponent);

        USE_CANDIDATE_LOG.reset();
        CompletableFuture<IceProcessingState> controllingDone = whenDone(controlling);
        CompletableFuture<IceProcessingState> controlledDone = whenDone(controlled);
        // The controlled agent may start first, as when signalling reaches the peers at different times. Its checks
        // then arrive before the controlling agent runs; ice4j queues them and fires triggered checks for them when
        // the controlling agent starts (Agent.preDiscoveredPairsQueue).
        controlled.startConnectivityEstablishment();
        Thread.sleep(headStartMillis);
        controlling.startConnectivityEstablishment();
        assertEquals(IceProcessingState.COMPLETED, controllingDone.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(IceProcessingState.COMPLETED, controlledDone.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        if (USE_CANDIDATE_LOG.installed()) {
            // A second nomination's check may still be on its way when the agents complete.
            Thread.sleep(200);
        }

        long gap = validatedAt.size() >= 2 ? Math.abs(validatedAt.get(1) - validatedAt.get(0)) / 1000 : -1;
        return new Outcome(Set.copyOf(nominated), USE_CANDIDATE_LOG.pairs(), gap);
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
     * Collects the pairs from ConnectivityCheckClient's DEBUG line "Add USE-CANDIDATE in check for: <pair>", logged
     * for every check sent with USE-CANDIDATE. Only one controlling agent runs at a time.
     */
    private static final class UseCandidateLog extends Handler {

        private static final String PREFIX = "Add USE-CANDIDATE in check for: ";

        private final Set<String> pairs = ConcurrentHashMap.newKeySet();
        private Logger logger;

        void install() {
            if (logger == null) {
                logger = Logger.getLogger(ConnectivityCheckClient.class.getName());
                logger.setLevel(Level.FINE);
                logger.setUseParentHandlers(false);
                logger.addHandler(this);
            }
        }

        void uninstall() {
            if (logger != null) {
                logger.removeHandler(this);
                logger.setUseParentHandlers(true);
                logger.setLevel(null);
                logger = null;
            }
        }

        boolean installed() {
            return logger != null;
        }

        void reset() {
            pairs.clear();
        }

        Set<String> pairs() {
            return Set.copyOf(pairs);
        }

        @Override
        public void publish(LogRecord record) {
            String message = record.getMessage();
            int at = message == null ? -1 : message.indexOf(PREFIX);
            if (at >= 0) {
                pairs.add(message.substring(at + PREFIX.length()).trim());
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }

    /**
     * Runs on the controlling agent's pair events before DefaultNominator, on the ice4j thread that fires them. It
     * holds back DefaultNominator for the pair validated first until another pair has been nominated. It changes no
     * ice4j state.
     */
    private static final class Interleaver implements PropertyChangeListener {

        private final CountDownLatch otherPairNominated = new CountDownLatch(1);
        private CandidatePair firstValidated;
        private volatile boolean forced;

        /** Whether the pair validated first was nominated only after the other pair. */
        boolean forced() {
            return forced;
        }

        @Override
        public void propertyChange(PropertyChangeEvent event) {
            if (!(event.getSource() instanceof CandidatePair pair)) {
                return;
            }
            if (IceMediaStream.PROPERTY_PAIR_VALIDATED.equals(event.getPropertyName())) {
                synchronized (this) {
                    if (firstValidated != null) {
                        return;
                    }
                    firstValidated = pair;
                }
                try {
                    forced = otherPairNominated.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (IceMediaStream.PROPERTY_PAIR_NOMINATED.equals(event.getPropertyName())) {
                synchronized (this) {
                    if (firstValidated != null && pair != firstValidated) {
                        otherPairNominated.countDown();
                    }
                }
            }
        }
    }
}
