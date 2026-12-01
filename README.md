# ice4j: two candidate pairs nominated, data sent on a pair the peer discards

Reproduction of an [ice4j](https://github.com/jitsi/ice4j) bug: when two candidate pairs of a component have the same
priority, the controlling agent can nominate both of them. Its `ComponentSocket` then sends on the pair nominated
first, while ICE selects the pair confirmed first. When those differ, the controlled agent discards every datagram,
because it never authorized that address.

## Summary

- **When:** an agent has two host candidates, e.g. IPv4 and IPv6. ice4j gives both the same priority, so their pairs
  have the same pair priority too. This is the default on any dual-stack host.
- **What goes wrong:** the valid list (`TreeSet`, compared by priority only) keeps only one of the two pairs. The
  check in `Agent.nominate` that prevents a second nomination only looks at the valid list, so the controlling agent
  can nominate both pairs and send USE-CANDIDATE on both.
- **Effect:** the `ComponentSocket` sends on the first *nominated* pair, ICE selects the first *confirmed* one, and
  the two agents can even select different pairs. If the peer never validated the pair the data is sent on, it drops
  every datagram ("Discarded N packets"). ICE reports Completed on both sides; the connection never recovers.
- **How often:** about 1 in 2,000 connections in the CI of the [FAForever ICE adapter](https://github.com/FAForever/java-ice-adapter)
  (e.g. [this run](https://github.com/FAForever/java-ice-adapter/actions/runs/46723055117)). It needs the two
  connectivity check responses to be processed back to back, which happens when the process is briefly short of CPU.
- **Reproduction:** `./run.sh` shows each defect deterministically in about a minute. `./run.sh unforced` shows the
  double nomination happening on its own.

Tested with ice4j `3.2-25-g05f5c66`. The code involved is unchanged on master (`80c19528`, 2026-11-24).

## Run it

Requires Docker or Podman. The tests run in a container, because they need an interface with both an IPv4 and an IPv6
address, and the unforced run needs a CPU limit.

```sh
./run.sh            # deterministic tests
./run.sh unforced   # plain ICE between two agents, repeated, under a CPU limit
```

`CONTAINER_CLI=podman` selects Podman; by default `docker` is used if it is installed. Another ice4j version can be
tested with `ICE4J_VERSION=… ./run.sh`.

The tests can also run directly with `mvn test` (JDK 21) on a machine with a network interface that has an IPv4 and an
IPv6 address. They are skipped otherwise.

The tests assert what ice4j should do, so **they fail while the bug exists**.

## Expected output

### `./run.sh`

All 6 tests fail (messages shortened):

```
EqualPriorityPairsTest.hostCandidatesOfOneComponentHaveDifferentPriorities
  host candidates: [… 2130706431 fd42:1ce4:0:1::5 6100 typ host, … 2130706431 172.31.250.5 6100 typ host]
  ==> expected: not equal but was: <2130706431>
EqualPriorityPairsTest.validListHoldsEveryValidatedPair
  the nominated IPv4 pair is valid, but not in the valid list (same priority as the IPv6 pair: 9151314442783293438)
EqualPriorityPairsTest.controllingAgentNominatesOnlyOnePair
  the IPv6 pair was nominated as well, after the IPv4 pair
EqualPriorityPairsTest.componentSocketSendsOnTheSelectedPair
  data did not go over the selected IPv6 pair; it went to the IPv4 pair's remote address: true
EqualPriorityPairsTest.controlledAgentReceivesWhatTheControllingAgentSends
  the controlled agent discarded the data: the controlling agent's component socket sent it from /172.31.250.5:6100,
  although both agents selected the IPv6 pair
TwoAgentsTest.whenTheOtherPairIsNominatedFirst
  the controlling agent nominated 2 pairs; the component socket does not use the selected pair;
  the agents selected different pairs
    nominated by the controlling agent: [172.31.250.5:6100 -> 172.31.250.5:6600, [fd42:…:5]:6100 -> [fd42:…:5]:6600]
    selected by the controlling agent: [fd42:…:5]:6100 -> [fd42:…:5]:6600
    selected by the controlled agent:  172.31.250.5:6100 -> 172.31.250.5:6600 (reversed)
    controlling component socket sends from: /172.31.250.5:6100
```

### `./run.sh unforced`

Plain ICE, nothing forced. Runs in which the controlling agent nominated two pairs are listed. Output of one run
(1,500 iterations):

```
1 of 1500 runs broken
runs with both pairs validated: 1492; gap between the validations in us: min 0, 1% 17789, 10% 20174, median 20619; under 100 us: 2
run 642: the controlling agent nominated 2 pairs
  nominated by the controlling agent: [10.89.0.11:6100/udp/host -> 10.89.0.11:6600/udp/host (data.RTP), [fd93:65de:3b35:4927:0:0:0:b]:6100/udp/host -> [fd93:65de:3b35:4927:0:0:0:b]:6600/udp/host (data.RTP)]
  selected by the controlling agent: [fd93:65de:3b35:4927:0:0:0:b]:6100/udp -> [fd93:65de:3b35:4927:0:0:0:b]:6600/udp
  selected by the controlled agent:  [fd93:65de:3b35:4927:0:0:0:b]:6100/udp -> [fd93:65de:3b35:4927:0:0:0:b]:6600/udp (reversed)
  controlling component socket sends from: /[fd93:65de:3b35:4927:0:0:0:b]:6100
```

The count varies between runs. Measured so far:

| Setup | Runs | Two pairs nominated |
|---|---|---|
| Linux container, `--cpus 0.2` | 7,000 | 6 |
| Linux container, no CPU limit | 500 | 0 |
| macOS, idle and with all cores busy | 6,000 | 0 |

The gap between the two `PROPERTY_PAIR_VALIDATED` events is normally about 20 ms (Ta). The race needs it to be a few
microseconds, which the CPU limit causes in about 1 of 350 runs.

In all 6 unforced hits the pair nominated first was also confirmed first, so the component socket happened to use the
selected pair. The harmful order (confirmed in reverse, as on CI) is shown deterministically by the other tests.

## What the reproduction does

Each agent harvests exactly two host candidates on the same port, an IPv4 and an IPv6 one (restricted with
`org.ice4j.ice.harvest.ALLOWED_ADDRESSES`), like the FAF ICE adapter on the CI runners. The tests live in package
`org.ice4j.ice`, like ice4j's own tests, so they can be copied into ice4j unchanged.

- [`EqualPriorityPairsTest`](src/test/java/org/ice4j/ice/EqualPriorityPairsTest.java): single-threaded, no timing.
  Each test calls the methods the connectivity checks call, in the order of the CI log, and checks one defect. The
  last test ends with the CI symptom: the controlled agent's `ComponentSocket` discards the data.
- [`TwoAgentsTest`](src/test/java/org/ice4j/ice/TwoAgentsTest.java): two agents in one JVM, real UDP, real
  connectivity checks.
  - `whenTheOtherPairIsNominatedFirst` forces the order of events from the CI log. A pair listener, registered before
    `DefaultNominator`, holds back the nomination of the pair validated first until the other pair has been
    nominated. It only delays ice4j's threads and changes no state.
  - `withoutInterference` runs plain ICE many times and reports every run in which the controlling agent nominated
    two pairs, its component socket did not use the selected pair, or the agents selected different pairs. The
    controlled agent starts 100 ms before the controlling one, as it does when signalling reaches the peers at
    different times. The race needs check responses to be processed back to back, which happens when the process is
    briefly starved of CPU; `run.sh` limits the container to 0.2 CPU for that. Without a CPU limit, or on macOS, it
    did not occur in 6,000 runs.

## Cause

Line numbers refer to ice4j `3.2-25-g05f5c66`.

1. **Equal priorities.** `Candidate.getLocalPreference` (:539–543) returns the maximum while the component has fewer
   than two host candidates, so the first two host candidates harvested get the same priority, whatever their
   address family. RFC 8445 §5.1.2.1 requires a unique local preference per candidate.
2. **The valid list keeps one pair per priority.** `IceMediaStream.validList` (:96) is a `TreeSet`, ordered by
   `CandidatePair.compareTo` (:426), which compares priority only. `addToValidList` (:669) therefore doesn't add the
   second of two equal-priority pairs, but `CandidatePair.validate` still fires `PROPERTY_PAIR_VALIDATED` for it.
3. **Two nominations.** `DefaultNominator` (`NOMINATE_FIRST_VALID`, :136–145) calls `Agent.nominate` for each
   validated pair. `Agent.nominate` (:1879) refuses only if `validListContainsNomineeForComponent` (:715) finds a
   nominated pair in the valid list. If the pair missing from the list is nominated first, the check can't see it,
   and the other pair is nominated too. Both carry USE-CANDIDATE.
4. **The component socket follows the first nomination.** `ComponentSocket.propertyChange` (:144–177) fixes the
   active socket at the first `PROPERTY_PAIR_NOMINATED` event. On the controlling agent, `CandidatePair.nominate`
   fires it when the pair is nominated, not when the nomination is confirmed. The selected pair is the first
   confirmed nomination (`CheckList.handleNominationConfirmed`, :402–416). `MergingDatagramSocket.send` (:192) always
   uses the active socket.
5. **The peer discards the data.** The controlled agent confirms the nomination of a pair it has already validated,
   selects it, and removes its waiting pairs (`CheckList.handleNominationConfirmed`, :428). Its `ComponentSocket` only
   accepts datagrams from remote addresses of pairs that reached SUCCEEDED on its side (`addAuthorizedAddress`, :90
   and :140), so `MergingDatagramSocket.accept` (:452) drops everything from the other address ("Discarded N packets",
   :526). Dropped datagrams don't count as accepted, so the active socket never moves.

## Impact

The controlling agent's application data never reaches the peer, although ICE completed on both sides. With the
FAF ICE adapter this showed up as games where one player never received the other's traffic, in about 1 of 2,000
connections on CI runners.

## Possible fix

Any one of these breaks the chain; together they make it robust:

- Make `CandidatePair.compareTo` consistent with `equals` (break ties, e.g. by foundation or addresses), or don't
  keep the valid list in a `TreeSet`.
- Have `Agent.nominate` check every pair of the component for a nomination, not only the valid list.
- Assign unique local preferences once all host candidates are known (RFC 8421 describes an order for dual-stack
  hosts).
- Have `ComponentSocket` follow the selected pair (the confirmed nomination) instead of the first nomination.

**Workaround** outside ice4j: send from the selected pair's own socket instead of through the `ComponentSocket`. See
[FAForever/java-ice-adapter#118](https://github.com/FAForever/java-ice-adapter/pull/118).
