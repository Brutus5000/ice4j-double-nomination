package org.ice4j.ice;

import static org.ice4j.ice.TwoHostAddresses.createComponent;
import static org.ice4j.ice.TwoHostAddresses.ipv4Candidate;
import static org.ice4j.ice.TwoHostAddresses.ipv6Candidate;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.ice4j.Transport;
import org.ice4j.TransportAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Single-threaded tests of the three defects that together let the controlling agent nominate two candidate pairs of
 * one component. No race and no timing: each test calls the methods the connectivity checks call, in the order in
 * which the double nomination happens. They assert what ice4j should do, so they fail while the defects exist.
 *
 * <p>Setup: the controlling agent has an IPv4 and an IPv6 host candidate, both on the same port, and a candidate pair
 * for each, to remote addresses where nothing answers.
 */
class EqualPriorityPairsTest {

    private final List<Agent> agents = new ArrayList<>();
    private final List<DatagramSocket> sockets = new ArrayList<>();

    private Agent controlling;
    private IceMediaStream stream;
    private Component component;

    @BeforeAll
    static void configureIce4j() throws Exception {
        TwoHostAddresses.configure();
    }

    @BeforeEach
    void createControllingAgent() throws Exception {
        controlling = new Agent();
        controlling.setControlling(true);
        agents.add(controlling);
        stream = controlling.createMediaStream("data");
        component = createComponent(controlling, stream, 6100);
    }

    @AfterEach
    void free() {
        sockets.forEach(DatagramSocket::close);
        TwoHostAddresses.freeAll(agents);
    }

    /**
     * Defect 1. RFC 8445 §5.1.2.1: "When there are multiple candidates for a particular component for a particular
     * data stream that have the same type, the local preference MUST be unique for each one." ice4j's
     * {@code Candidate.getLocalPreference} returns the maximum while the component has fewer than two host candidates,
     * i.e. for the first two candidates harvested.
     */
    @Test
    void hostCandidatesOfOneComponentHaveDifferentPriorities() {
        assertNotEquals(
                ipv4Candidate(component).getPriority(),
                ipv6Candidate(component).getPriority(),
                "host candidates: " + component.getLocalCandidates());
    }

    /**
     * Defect 2. {@code IceMediaStream.validList} is a {@code TreeSet}, and {@code CandidatePair.compareTo} compares
     * priority only. Of two pairs with the same priority, the second one is not added, although {@code validate()}
     * marks it valid and fires PAIR_VALIDATED for it.
     */
    @Test
    void validListHoldsEveryValidatedPair() throws Exception {
        CandidatePair ipv6Pair = pairTo(ipv6Candidate(component));
        CandidatePair ipv4Pair = pairTo(ipv4Candidate(component));

        // The IPv6 pair is validated first, then the IPv4 pair.
        stream.addToValidList(ipv6Pair);
        stream.addToValidList(ipv4Pair);
        assertTrue(ipv4Pair.isValid());

        assertTrue(
                validList(stream).stream().anyMatch(pair -> pair == ipv4Pair),
                "the IPv4 pair is valid, but not in the valid list (same priority as the IPv6 pair: "
                        + ipv4Pair.getPriority() + ")");
    }

    /**
     * The valid list's contents. Read through reflection because ice4j has no accessor for it, and the one this test
     * used before ({@code validListContainsNomineeForComponent}) is gone with the fix (jitsi/ice4j#329). Compared by
     * identity, because a {@code TreeSet}'s {@code contains} would match the other pair of the same priority.
     */
    private static Collection<?> validList(IceMediaStream stream) throws ReflectiveOperationException {
        Field field = IceMediaStream.class.getDeclaredField("validList");
        field.setAccessible(true);
        Collection<?> validList = (Collection<?>) field.get(stream);
        synchronized (validList) {
            return new ArrayList<>(validList);
        }
    }

    /**
     * Defect 3. {@code Agent.nominate} refuses a second nomination only if the valid list holds a nominated pair. A
     * nominated pair missing from the list (see above) does not count, so a second pair of the same component is
     * nominated: its nominated flag is set, PROPERTY_PAIR_NOMINATED fires, and a triggered check with USE-CANDIDATE
     * is scheduled for it. RFC 8445 §8.1.1: once the controlling agent has successfully nominated a candidate pair,
     * it must not nominate another pair for the same component.
     */
    @Test
    void controllingAgentNominatesOnlyOnePair() throws Exception {
        CandidatePair ipv6Pair = pairTo(ipv6Candidate(component));
        CandidatePair ipv4Pair = pairTo(ipv4Candidate(component));
        stream.addToValidList(ipv6Pair);
        stream.addToValidList(ipv4Pair);

        // DefaultNominator handles both PAIR_VALIDATED events; the one for the IPv4 pair reaches Agent.nominate first.
        controlling.nominate(ipv4Pair);
        controlling.nominate(ipv6Pair);

        assertTrue(ipv4Pair.isNominated());
        assertFalse(ipv6Pair.isNominated(), "the IPv6 pair was nominated as well, after the IPv4 pair");
    }

    /** A pair from {@code local} to a remote host candidate where nothing answers. */
    private CandidatePair pairTo(LocalCandidate local) throws Exception {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress(local.getTransportAddress().getAddress(), 0));
        sockets.add(socket);
        InetSocketAddress address = (InetSocketAddress) socket.getLocalSocketAddress();
        RemoteCandidate remote = new RemoteCandidate(
                new TransportAddress(address.getAddress(), address.getPort(), Transport.UDP),
                component,
                CandidateType.HOST_CANDIDATE,
                "1",
                local.getPriority(),
                null);
        component.addRemoteCandidate(remote);
        return new CandidatePair(local, remote);
    }
}
