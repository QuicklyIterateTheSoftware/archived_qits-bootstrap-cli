#!/bin/sh
# Builds this CLI from public addresses alone (qits-4814): GitHub, Maven Central, and nothing of the
# platform. The program that brings the platform up cannot need the platform's registry to be built.
#
#   docker/cold-build.sh           the fast-jar the payload image runs, in target/quarkus-app
#   docker/cold-build.sh -Dnative  the native binary; any arguments go to the CLI's own build
#
# docker/Dockerfile.bootstrap and the release gate both run this file, so the gate checks the build a
# bare machine does. It needs a JDK 25 and git.
set -eu
cd "$(dirname "$0")/.."
org=${QITS_ORG_URL:-https://github.com/QuicklyIterateTheSoftware}
[ "$#" -gt 0 ] || set -- -Dquarkus.build.skip=false \
    -Dquarkus.package.jar.enabled=true -Dquarkus.package.jar.type=fast-jar
# The image has Maven and no wrapper; a checkout has the wrapper.
mvn=mvn
[ ! -x mvnw ] || mvn=$PWD/mvnw

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The platform's Maven repository is an empty directory here. The pom takes the address from this
# variable. "Not found" is an answer Maven goes on from, and the registry's 401 is not: it reads the
# poms of the test dependencies even for a build that uses none of them.
mkdir "$work/no-registry"
export QITS_MAVEN_REPOSITORY_URL="file://$work/no-registry"

# One platform jar, built from its repository's release tag into the local Maven repository. The
# version is the pom's, so a bump of the pom is a bump here.
install_release() {
    repository=$1
    property=$2
    shift 2
    version=$(sed -n "s|.*<$property>\(.*\)</$property>.*|\1|p" pom.xml)
    test -n "$version" || { echo "pom.xml has no <$property>" >&2; exit 1; }
    echo "building $repository $version from $org"
    # Three attempts: one connection that breaks must not cost the whole build.
    attempt=1
    until git -c advice.detachedHead=false clone -q --depth 1 --branch "$version" \
            "$org/$repository" "$work/$repository"; do
        [ "$attempt" -lt 3 ] || { echo "cannot clone $version of $org/$repository" >&2; exit 1; }
        attempt=$((attempt + 1))
        sleep 5
    done
    (cd "$work/$repository" && "$mvn" -B -ntp -q install -DskipTests "$@")
}

# Every platform jar the CLI compiles or runs with. Each builds from Maven Central alone.
# ColdBuildTest compares this list with the pom.
install_release qits-bootstrap-javalib qits.bootstrap-graph.version
install_release qits-containers-javalib qits.containers-driver.version
install_release qits-integrations-quarkus-javalib qits.id-core.version -pl qits-id-core -am

# The goals and not `package`: that phase resolves the test dependencies too, also with -DskipTests,
# and the golden masters among them come from the platform's registry only.
"$mvn" -B -ntp resources:resources compiler:compile quarkus:build "$@"
