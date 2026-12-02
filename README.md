# ice4j: the controlling agent nominates two candidate pairs of one component

Reproduction of an [ice4j](https://github.com/jitsi/ice4j) bug: when two candidate pairs of a component have the same
priority, the controlling agent can nominate both of them. RFC 8445 §8.1.1 does not allow that: once the controlling
agent has nominated a pair, it must not nominate another pair for the same component.

Tested with ice4j `3.2-25-g05f5c66`. The code involved is unchanged on master (`80c19528`, 2026-11-24).

Related: [jitsi/ice4j#43](https://github.com/jitsi/ice4j/issues/43) (candidates with the same priority) and
[jitsi/ice4j#198](https://github.com/jitsi/ice4j/pull/198) (the protection against double nomination that this gets
around).

## Summary

Three defects combine:

1. **Equal priorities.** The first two host candidates of a component get the same priority, whatever their address
   family. On a dual-stack host (an IPv4 and an IPv6 address) that is the default, and their pairs then have the same
   pair priority too.
2. **The valid list keeps one pair per priority.** `IceMediaStream.validList` is a `TreeSet` ordered by
   `CandidatePair.compareTo`, which compares priority only. The second of two equal-priority pairs is not added, yet it
   is marked valid and `PROPERTY_PAIR_VALIDATED` fires for it.
3. **`Agent.nominate` only looks at the valid list.** It refuses a second nomination only if the valid list holds a
   nominated pair. When the pair missing from the list is nominated first, that check can't see it, and the other
   pair is nominated as well.

The result: two pairs of the same component with `isNominated() == true` and a `PROPERTY_PAIR_NOMINATED` event for
each, and a triggered check with USE-CANDIDATE scheduled for each. Anything that reacts to `PROPERTY_PAIR_NOMINATED`
sees two nominations; `ComponentSocket`, for example, fixes its active socket at the first one, which need not be the
pair that ends up selected.

Whether the second USE-CANDIDATE check actually goes out depends on timing: `CheckList.handleNominationConfirmed`
drops waiting triggered checks once a pair is selected.

We found this while investigating lost connections in the [FAForever ICE adapter](https://github.com/FAForever/java-ice-adapter),
whose agents have an IPv4 and an IPv6 host candidate.

## Run it

Requires Docker or Podman. The tests run in a container because they need a network interface with both an IPv4 and
an IPv6 address.

```sh
./run.sh            # deterministic tests, about a minute
```

`CONTAINER_CLI=podman` selects Podman; by default `docker` is used if it is installed. Another ice4j version can be
tested with `ICE4J_VERSION=… ./run.sh`.

The tests also run directly with `mvn test` (JDK 21) on a machine whose network interface has an IPv4 and an IPv6
address; without one they are skipped. `mvn test` includes the unforced test with 200 runs.

The deterministic tests assert what ice4j should do, so **they fail while the bug exists**.

## Expected output

### `./run.sh`

All 4 tests fail:

```
EqualPriorityPairsTest.hostCandidatesOfOneComponentHaveDifferentPriorities
  host candidates: [candidate:1 1 udp 2130706431 fd42:1ce4:0:1:0:0:0:d 6100 typ host, candidate:2 1 udp 2130706431 172.31.250.13 6100 typ host]
  ==> expected: not equal but was: <2130706431>
EqualPriorityPairsTest.validListHoldsEveryValidatedPair
  the nominated IPv4 pair is valid, but not in the valid list (same priority as the IPv6 pair: 9151314442783293438)
EqualPriorityPairsTest.controllingAgentNominatesOnlyOnePair
  the IPv6 pair was nominated as well, after the IPv4 pair
TwoAgentsTest.whenThePairMissingFromTheValidListIsNominatedFirst
  the controlling agent nominated 2 pairs: [172.31.250.13:6100/udp/host -> 172.31.250.13:6600/udp/host (data.RTP), [fd42:1ce4:0:1:0:0:0:d]:6100/udp/host -> [fd42:1ce4:0:1:0:0:0:d]:6600/udp/host (data.RTP)]
    and sent USE-CANDIDATE on 1: [172.31.250.13:6100/udp/host -> 172.31.250.13:6600/udp/host (data.RTP)]
  ==> expected: <1> but was: <2>
```

## Seen without forcing

In the CI of the FAForever ICE adapter
([run 46723055117](https://github.com/FAForever/java-ice-adapter/actions/runs/46723055117), artifact
`integration-test-failures-ubuntu-latest`), the controlling agent's ice4j log for one connection reads:

```
INFO: Pair succeeded: [fe80:0:0:0:7e1e:52ff:feb0:8712]:6687/udp/host -> [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp/host (faData.RTP).
INFO: Adding allowed address: [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp
INFO: Pair validated: [fe80:0:0:0:7e1e:52ff:feb0:8712]:6687/udp/host -> [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp/host (faData.RTP).
INFO: Pair succeeded: 10.1.1.101:6687/udp/host -> 10.1.1.101:6588/udp/host (faData.RTP).
INFO: Adding allowed address: 10.1.1.101:6588/udp
INFO: Pair validated: 10.1.1.101:6687/udp/host -> 10.1.1.101:6588/udp/host (faData.RTP).
INFO: Nominate (first valid): 10.1.1.101:6687/udp/host -> 10.1.1.101:6588/udp/host (faData.RTP).
INFO: Nominate (first valid): [fe80:0:0:0:7e1e:52ff:feb0:8712]:6687/udp/host -> [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp/host (faData.RTP).
INFO: Pair succeeded: [fe80:0:0:0:7e1e:52ff:feb0:8712]:6687/udp/host -> [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp/host (faData.RTP).
INFO: Nomination confirmed for pair: [fe80:0:0:0:7e1e:52ff:feb0:8712]:6687/udp/host -> [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp/host (faData.RTP).
INFO: Selected pair for stream faData.RTP: [fe80:0:0:0:7e1e:52ff:feb0:8712]:6687/udp/host -> [fe80:0:0:0:7e1e:52ff:feb0:8712]:6588/udp/host (faData.RTP)
```

Both host candidates have priority 2130706431. The IPv6 pair is validated first, then the IPv4 pair, and the IPv4
pair is nominated first. `DefaultNominator` logs "Nominate (first valid)" before `Agent.nominate` decides, so the two
lines alone don't prove two nominations. These do:

- The controlled agent selected the IPv6 pair. A controlled agent only does that after receiving USE-CANDIDATE for
  it, so the IPv6 pair was nominated.
- The controlling agent's `ComponentSocket` sent the application data from `10.1.1.101:6687`, the IPv4 pair's local
  address. `ComponentSocket` picks its active socket at the first `PROPERTY_PAIR_NOMINATED` event, so the IPv4 pair
  was nominated, and before the IPv6 pair.

How often this happens without forcing depends on thread scheduling. `TwoAgentsTest.withoutInterference` runs plain
ICE between two agents repeatedly (`./run.sh unforced`: 1,500 runs in a container limited to 0.2 CPU, about
15 minutes). Measured so far:

| Setup | Runs | Two pairs nominated |
|---|---|---|
| Linux container, `--cpus 0.2`, 2026-12-01 | 7,000 | 6 |
| Linux container, `--cpus 0.2`, 2026-12-02 | 10,500 | 0 |
| Linux container, no CPU limit | 500 | 0 |
| macOS, idle and with all cores busy | 6,000 | 0 |

The race needs the two check responses to be processed within microseconds of each other, instead of the usual Ta
(20 ms) apart. How often that happens varies with the host: the runs on 2026-12-01 had about three times as many
such close calls as those on 2026-12-02. So the unforced run may well find nothing; the deterministic tests above
don't depend on it.

## What the reproduction does

Each agent harvests exactly two host candidates on the same port, an IPv4 and an IPv6 one, restricted with
`org.ice4j.ice.harvest.ALLOWED_ADDRESSES`. The tests live in package `org.ice4j.ice`, like ice4j's own tests, so they
can be copied into ice4j unchanged.

- [`EqualPriorityPairsTest`](src/test/java/org/ice4j/ice/EqualPriorityPairsTest.java): single-threaded, no timing.
  One test per defect. They call the methods the connectivity checks call (`IceMediaStream.addToValidList`,
  `Agent.nominate`) in the order in which the double nomination happens.
- [`TwoAgentsTest`](src/test/java/org/ice4j/ice/TwoAgentsTest.java): two agents in one JVM, real UDP, real
  connectivity checks.
  - `whenThePairMissingFromTheValidListIsNominatedFirst` makes the order of events deterministic. A pair listener,
    registered before `DefaultNominator`, holds back the nomination of the pair validated first until the other pair
    has been nominated. It only delays one ice4j thread and changes no state.
  - `withoutInterference` runs plain ICE many times and lists the runs in which the controlling agent nominated two
    pairs (see "Seen without forcing"). The controlled agent starts 100 ms before the controlling one, as it does when
    signalling reaches the peers at different times.

The tests count nominations by `PROPERTY_PAIR_NOMINATED` events from the controlling agent's stream. The forced test
also reports the pairs that carried USE-CANDIDATE, from ice4j's DEBUG line "Add USE-CANDIDATE in check for: …". The
unforced test doesn't: turning on DEBUG logging in `ConnectivityCheckClient` changes the timing of the very threads
that race.

## Cause

Line numbers refer to ice4j `3.2-25-g05f5c66`.

1. `Candidate.getLocalPreference` (:539–543) returns the maximum (65535) while the component has fewer than two host
   candidates, so the first two host candidates harvested get the same priority. RFC 8445 §5.1.2.1: "When there are
   multiple candidates for a particular component for a particular data stream that have the same type, the local
   preference MUST be unique for each one."
2. `IceMediaStream.validList` (:96) is a `TreeSet<CandidatePair>`. `CandidatePair.compareTo` (:426) compares
   priority only, so `addToValidList` (:669) finds an "equal" pair already present and doesn't add the second one.
   `CandidatePair.validate` (:691) still marks it valid and fires `PROPERTY_PAIR_VALIDATED`.
3. `DefaultNominator` (`NOMINATE_FIRST_VALID`, :136–145) calls `Agent.nominate` for each validated pair, on the
   thread that processed the check response. Both `DefaultNominator` (since
   [#198](https://github.com/jitsi/ice4j/pull/198)) and `Agent.nominate` (:1879) skip the nomination only if
   `IceMediaStream.validListContainsNomineeForComponent` (:715, called at :1894) finds a nominated pair in the valid
   list. If the pair missing from the list is nominated first, the other pair passes the check:
   `CandidatePair.nominate` (:653) sets its flag, fires `PROPERTY_PAIR_NOMINATED`, and a triggered check with
   USE-CANDIDATE is scheduled.

The order in step 3 depends on which response thread reaches `Agent.nominate` first. Normally the responses arrive
Ta (20 ms) apart and the first nomination lands before the second pair is validated, so this only happens when both
responses are processed within microseconds of each other.

## Possible fix

Any one of these prevents the double nomination:

- Make `CandidatePair.compareTo` consistent with `equals` (break ties, e.g. by foundation or addresses), or keep the
  valid list in a structure that doesn't merge equal-priority pairs.
- Have `Agent.nominate` check every pair of the component for a nomination, not only the valid list.
- Assign unique local preferences once all host candidates are known. RFC 8421 describes an order for dual-stack
  hosts.
