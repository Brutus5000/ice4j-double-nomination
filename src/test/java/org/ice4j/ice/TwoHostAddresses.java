package org.ice4j.ice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Restricts ice4j's host harvesting to one IPv4 and one IPv6 address of one network interface, the setup of the CI
 * failure (an IPv4 address and an IPv6 link-local address). It lives in package {@code org.ice4j.ice}, like ice4j's
 * own tests, so the tests can use ice4j's protected methods and could be copied into ice4j unchanged.
 */
final class TwoHostAddresses {

    static InetAddress ipv4;
    static InetAddress ipv6;

    private TwoHostAddresses() {}

    /**
     * Picks the addresses and configures ice4j. ice4j reads this config when it harvests, so call it before the
     * first agent is created. Skips the test if no interface has both an IPv4 and an IPv6 address.
     */
    static synchronized void configure() throws IOException {
        if (ipv4 == null) {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                    continue;
                }
                InetAddress v4 = null;
                InetAddress v6 = null;
                for (InetAddress address : Collections.list(nif.getInetAddresses())) {
                    if (address instanceof Inet4Address && v4 == null) {
                        v4 = address;
                    } else if (address instanceof Inet6Address && (v6 == null || v6.isLinkLocalAddress())) {
                        // Prefer a routable IPv6 address; a link-local one works too (it did on CI).
                        v6 = address;
                    }
                }
                if (v4 != null && v6 != null) {
                    ipv4 = v4;
                    ipv6 = v6;
                    break;
                }
            }
        }
        assumeTrue(ipv4 != null, "needs a network interface with an IPv4 and an IPv6 address");
        System.setProperty(
                "org.ice4j.ice.harvest.ALLOWED_ADDRESSES", ipv4.getHostAddress() + ";" + ipv6.getHostAddress());
        System.setProperty("ice4j.harvest.mapping.aws.enabled", "false");
    }

    /**
     * Creates a component the way the FAF ICE adapter does: one port for all host candidates of the agent. Checks
     * that it got exactly the two host candidates.
     */
    static Component createComponent(Agent agent, IceMediaStream stream, int port) throws IOException {
        Component component = agent.createComponent(stream, port, port, port + 100);
        assertEquals(2, component.getLocalCandidates().size(), "host candidates: " + component.getLocalCandidates());
        return component;
    }

    static LocalCandidate ipv4Candidate(Component component) {
        return candidate(component, Inet4Address.class);
    }

    static LocalCandidate ipv6Candidate(Component component) {
        return candidate(component, Inet6Address.class);
    }

    private static LocalCandidate candidate(Component component, Class<? extends InetAddress> family) {
        return component.getLocalCandidates().stream()
                .filter(c -> family.isInstance(c.getTransportAddress().getAddress()))
                .findFirst()
                .orElseThrow();
    }

    /** The remote candidate {@code component} learns for {@code peerCandidate} through signalling. */
    static RemoteCandidate remoteCandidate(Component component, Candidate<?> peerCandidate) {
        RemoteCandidate remote = new RemoteCandidate(
                peerCandidate.getTransportAddress(),
                component,
                peerCandidate.getType(),
                peerCandidate.getFoundation(),
                peerCandidate.getPriority(),
                null);
        component.addRemoteCandidate(remote);
        return remote;
    }

    /** Gives {@code to} the ufrag, password and candidates of {@code from}, as signalling would. */
    static void signal(Agent from, Component fromComponent, Component toComponent) {
        IceMediaStream toStream = toComponent.getParentStream();
        toStream.setRemoteUfrag(from.getLocalUfrag());
        toStream.setRemotePassword(from.getLocalPassword());
        for (LocalCandidate local : fromComponent.getLocalCandidates()) {
            remoteCandidate(toComponent, local);
        }
    }

    /**
     * Whether {@code socket} receives a datagram with {@code payload} within {@code timeoutMillis}. Other datagrams,
     * e.g. STUN, are skipped.
     */
    static boolean receives(DatagramSocket socket, byte[] payload, long timeoutMillis) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        byte[] buffer = new byte[1500];
        while (true) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                return false;
            }
            socket.setSoTimeout((int) left);
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                return false;
            }
            if (Arrays.equals(payload, 0, payload.length, packet.getData(), packet.getOffset(), packet.getLength())) {
                return true;
            }
        }
    }

    static void freeAll(List<Agent> agents) {
        agents.forEach(Agent::free);
        agents.clear();
    }
}
