FROM maven:3.9-eclipse-temurin-21
ARG ICE4J_VERSION=3.2-25-g05f5c66
ENV ICE4J_VERSION=${ICE4J_VERSION}
WORKDIR /repro
COPY pom.xml .
COPY src src
# Compiles, and downloads everything the test run needs: surefire fetches its JUnit runner only when a test runs, so
# one quick test runs here, with its result ignored.
RUN mvn -q -B -Dice4j.version=${ICE4J_VERSION} -Dmaven.test.failure.ignore=true \
        -Dtest="EqualPriorityPairsTest#hostCandidatesOfOneComponentHaveDifferentPriorities" test > /dev/null
# The tests run when the container starts, so that run.sh can pick the network and CPU limit.
ENTRYPOINT ["sh", "-c", "exec mvn -B -o -q -Dice4j.version=${ICE4J_VERSION} -Dsurefire.failIfNoSpecifiedTests=false \"$@\" surefire:test", "--"]
