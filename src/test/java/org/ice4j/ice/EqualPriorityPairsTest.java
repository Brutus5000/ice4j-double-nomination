package org.ice4j.ice;

import static org.ice4j.ice.TwoHostAddresses.createComponent;
import static org.ice4j.ice.TwoHostAddresses.ipv4Candidate;
import static org.ice4j.ice.TwoHostAddresses.ipv6Candidate;
import static org.ice4j.ice.TwoHostAddresses.receives;
import static org.ice4j.ice.TwoHostAddresses.remoteCandidate;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Single-threaded tests of the defects behind a failure in the FAForever ICE adapter's CI
 * (https://github.com/FAForever/java-ice-adapter/actions/runs/46723055117). No race and no timing: each test calls the
 * ice4j methods the connectivity checks call, in the order of that run's log. They assert what ice4j should do, so they
 * fail while the defects exist.
 *
 * <p>Setup, as on CI: each agent has an IPv4 and an IPv6 host candidate, both on the same port. The controlling agent
 * has a pair for each address family.
 */
class EqualPriorityPairsTest {

    private static final byte[] PAYLOAD = "game data".getBytes(StandardCharsets.US_ASCII);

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
     * RFC 8445, 5.1.2.1: "When there are multiple candidates for a particular component for a particular data stream
     * that have the same type, the local preference MUST be unique for each one." ice4j's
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
     * {@code IceMediaStream.validList} is a {@code TreeSet}, and {@code CandidatePair.compareTo} compares priority only.
     * Of two pairs with the same priority, the second one is not added, although it is marked valid and
     * PAIR_VALIDATED fires for it. Here it shows as a nominated valid pair that the stream does not know about.
     */
    @Test
    void validListHoldsEveryValidatedPair() throws Exception {
        CandidatePair ipv6Pair = pairToReceiver(ipv6Candidate(component));
        CandidatePair ipv4Pair = pairToReceiver(ipv4Candidate(component));

        // CI log: "Pair validated" for the IPv6 pair, then for the IPv4 pair.
        stream.addToValidList(ipv6Pair);
        stream.addToValidList(ipv4Pair);
        assertTrue(ipv4Pair.isValid());

        // CI log: "Nominate (first valid)" for the IPv4 pair.
        controlling.nominate(ipv4Pair);
        assertTrue(ipv4Pair.isNominated());

        assertTrue(
                stream.validListContainsNomineeForComponent(component),
                "the nominated IPv4 pair is valid, but not in the valid list (same priority as the IPv6 pair: "
                        + ipv4Pair.getPriority() + ")");
    }

    /**
     * {@code Agent.nominate} refuses a second nomination only if the valid list holds a nominated pair. A nominated
     * pair missing from the list (see above) does not count, so the controlling agent nominates a second pair and
     * sends USE-CANDIDATE on both.
     */
    @Test
    void controllingAgentNominatesOnlyOnePair() throws Exception {
        CandidatePair ipv6Pair = pairToReceiver(ipv6Candidate(component));
        CandidatePair ipv4Pair = pairToReceiver(ipv4Candidate(component));
        stream.addToValidList(ipv6Pair);
        stream.addToValidList(ipv4Pair);

        // CI log: "Nominate (first valid)" for the IPv4 pair, then for the IPv6 pair.
        controlling.nominate(ipv4Pair);
        controlling.nominate(ipv6Pair);

        assertTrue(ipv4Pair.isNominated());
        assertFalse(ipv6Pair.isNominated(), "the IPv6 pair was nominated as well, after the IPv4 pair");
    }

    /**
     * {@code ComponentSocket} fixes its active socket at the first PAIR_NOMINATED event, which the controlling agent
     * fires when it nominates a pair, not when the nomination is confirmed. The selected pair is the first one
     * confirmed. After the double nomination above, the component socket sends on a pair that is not selected.
     */
    @Test
    void componentSocketSendsOnTheSelectedPair() throws Exception {
        DatagramSocket ipv4Receiver = receiver(TwoHostAddresses.ipv4);
        DatagramSocket ipv6Receiver = receiver(TwoHostAddresses.ipv6);
        CandidatePair ipv6Pair = pair(ipv6Candidate(component), ipv6Receiver);
        CandidatePair ipv4Pair = pair(ipv4Candidate(component), ipv4Receiver);
        stream.addToValidList(ipv6Pair);
        stream.addToValidList(ipv4Pair);
        controlling.nominate(ipv4Pair);
        controlling.nominate(ipv6Pair);

        // CI log: "Nomination confirmed for pair" and "Selected pair" for the IPv6 pair.
        stream.getCheckList().setState(CheckListState.RUNNING);
        controlling.nominationConfirmed(ipv6Pair);
        assertSame(ipv6Pair, component.getSelectedPair());

        component.getComponentSocket().send(new DatagramPacket(PAYLOAD, PAYLOAD.length));

        assertTrue(
                receives(ipv6Receiver, PAYLOAD, 1000),
                "data did not go over the selected IPv6 pair; it went to the IPv4 pair's remote address: "
                        + receives(ipv4Receiver, PAYLOAD, 1000));
    }

    /**
     * The failure seen on CI: the controlled agent drops what the controlling agent's component socket sends. The
     * controlled agent only accepts data from addresses of pairs that succeeded on its side. On CI it validated the
     * IPv6 pair, selected it when the USE-CANDIDATE check arrived, and then removed its waiting IPv4 pair, so the
     * IPv4 address never became allowed. Its log: "Discarded 101 packets. Last remote address: /10.1.1.101:6687".
     */
    @Test
    void controlledAgentReceivesWhatTheControllingAgentSends() throws Exception {
        Agent controlled = new Agent();
        controlled.setControlling(false);
        agents.add(controlled);
        IceMediaStream controlledStream = controlled.createMediaStream("data");
        Component controlledComponent = createComponent(controlled, controlledStream, 6600);

        CandidatePair ipv6Pair = new CandidatePair(
                ipv6Candidate(component), remoteCandidate(component, ipv6Candidate(controlledComponent)));
        CandidatePair ipv4Pair = new CandidatePair(
                ipv4Candidate(component), remoteCandidate(component, ipv4Candidate(controlledComponent)));
        CandidatePair controlledIpv6Pair = new CandidatePair(
                ipv6Candidate(controlledComponent), remoteCandidate(controlledComponent, ipv6Candidate(component)));

        // Controlling agent, as in the tests above.
        stream.addToValidList(ipv6Pair);
        stream.addToValidList(ipv4Pair);
        controlling.nominate(ipv4Pair);
        controlling.nominate(ipv6Pair);

        // Controlled agent: its check of the IPv6 pair succeeded, the USE-CANDIDATE check for it arrived, and it
        // selected the IPv6 pair. Its IPv4 pair never succeeded.
        controlledIpv6Pair.setStateSucceeded();
        controlledStream.addToValidList(controlledIpv6Pair);
        controlledStream.getCheckList().setState(CheckListState.RUNNING);
        controlled.nominationConfirmed(controlledIpv6Pair);

        // Controlling agent: the nomination of the IPv6 pair is confirmed.
        stream.getCheckList().setState(CheckListState.RUNNING);
        controlling.nominationConfirmed(ipv6Pair);
        assertSame(ipv6Pair, component.getSelectedPair());
        assertSame(controlledIpv6Pair, controlledComponent.getSelectedPair());

        DatagramSocket controlledSocket = controlledComponent.getComponentSocket();
        // Both agents use the IPv6 pair, so sending on it works.
        ((HostCandidate) ipv6Candidate(component))
                .getCandidateIceSocketWrapper()
                .send(new DatagramPacket(
                        PAYLOAD, PAYLOAD.length, ipv6Pair.getRemoteCandidate().getTransportAddress()));
        assertTrue(receives(controlledSocket, PAYLOAD, 1000), "the selected IPv6 pair itself does not work");

        // What the application sends goes through the component socket.
        component.getComponentSocket().send(new DatagramPacket(PAYLOAD, PAYLOAD.length));
        assertTrue(
                receives(controlledSocket, PAYLOAD, 1000),
                "the controlled agent discarded the data: the controlling agent's component socket sent it from "
                        + component.getComponentSocket().getLocalSocketAddress()
                        + ", although both agents selected the IPv6 pair");
    }

    private CandidatePair pairToReceiver(LocalCandidate local) throws Exception {
        return pair(local, receiver(local.getTransportAddress().getAddress()));
    }

    private CandidatePair pair(LocalCandidate local, DatagramSocket receiver) {
        InetSocketAddress address = (InetSocketAddress) receiver.getLocalSocketAddress();
        RemoteCandidate remote = new RemoteCandidate(
                new org.ice4j.TransportAddress(address.getAddress(), address.getPort(), org.ice4j.Transport.UDP),
                component,
                CandidateType.HOST_CANDIDATE,
                "1",
                local.getPriority(),
                null);
        component.addRemoteCandidate(remote);
        return new CandidatePair(local, remote);
    }

    private DatagramSocket receiver(java.net.InetAddress address) throws Exception {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress(address, 0));
        sockets.add(socket);
        return socket;
    }
}
