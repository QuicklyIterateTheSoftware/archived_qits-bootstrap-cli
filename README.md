# qits-bootstrap-cli

Brings the qits platform up on your workstation's docker daemon, **through the platform's own
pipeline**, and tells you what it is doing while it does it.

It replaced `qits-local-up.sh` of the wrapper repository; the way in is `bootstrap.sh` here (see
[Running it](#running-it)). The choreography is the shell port's, step for step; what is new is that
a four-hour bootstrap is no longer four hours of silence.

    ┌ qits-bootstrap · 41m12s elapsed · log qits-bootstrap-cli.log ─────────────────┐
    │   … 31 earlier phases done                                                    │
    │   ✓ 32/59 wait for the seed services (1m20s)                                  │
    │   ✓ 33/59 publish the qits binaries to the registry (12s)                     │
    │ ▸ 34/59 create the platform's repositories and register their names ⠹ 4s      │
    │      PUT http://prod-qits-githost:8080/git/6b0e…-9a5b-0001                    │
    │   25 phases pending — next: pre-seed release-train histories                  │
    ├───────────────────────────────────────────────────────────────────────────────┤
    │  qits-deployments-platform-frontend -> /git/1f0a…-4c3a  (created), registered │
    │  qits-observability-frontend -> /git/8b1f…-9a0c  (created), registered        │
    │  … the running step's own output, live                                        │
    └───────────────────────────────────────────────────────────────────────────────┘

The same run is also served at the bootstrap edge while it runs — see
[The browser view](#the-browser-view).

The progress endpoint is deliberately public: only `GET /`, `GET /state.json`, and `GET /events`
(SSE) exist, and progress text is redacted before it is published. The durable supervisor itself
publishes no host port. The bootstrap edge serves those three routes and nothing else: no build
resolves through it, no push goes through it, and there is no catch-all proxy.

## What a bootstrap build may fetch

A bootstrap first builds everything locally, so that the first services can start. Then it
hands every repository to the platform's own CI/CD, which builds and deploys all of it again.
That second build proves the bootstrap.

The local build fetches external dependencies from the internet: base images from Docker Hub,
quay.io and registry.access.redhat.com, jars from Maven Central, npm packages from
registry.npmjs.org, Go modules from proxy.golang.org, and the musl and zlib tarballs from their
upstream addresses. It does not have to work offline. The trial below lists every address.

What a seed build may not use is the platform's own servers: qits-artifacts, qits-mirror and the
git host. They do not exist yet. So the platform's own artifacts (jars, `@qits` npm packages, Go
modules, golden masters, pacts, platform-built base images) come from the `qits-maven-seed`,
`qits-npm-seed` and `qits-oci-seed` volumes, built from the checkouts' release tags. Where this
repository says a seed build dials "no server", it means no server of the platform's.

After the bootstrap, every build runs in the platform's CI/CD and fetches external dependencies
through the platform's mirror.

## Two modes

    qits-bootstrap bootstrap  # bring the platform up (the default when no mode is given)
    qits-bootstrap unwrap     # take it off this machine again

`unwrap` removes the seed STACK, the qits-marked swarm services, containers, images and networks
— services before containers, because removing a service task's container removes nothing: swarm
starts another one. `docker stack rm qits` comes first and the compose-era `compose down` stays
beside it, for a machine carrying a platform bootstrapped before the swarm cutover. **The volumes
stay** — they hold the databases, the registry's blobs and the git host's repositories.
`unwrap --with-volumes` is the full clean slate; `unwrap --with-data-volumes` removes the
`qits-*-data` volumes (and `qits-maven-seed`, `qits-npm-seed`, `qits-oci-seed` and any leftover
`qits-*-config` — the three seed pullers' docker credential volumes, dead since qits-2266 and
removable with either flag because they hold nothing); `unwrap --dry-run` lists what would go and
removes nothing.
`qits-edge-letsencrypt` and `qits-edge-acme` match neither pattern and are therefore kept by
`--with-data-volumes` — a certificate is rate-limited to re-issue, and a database reset is no reason
to lose one. The second of the two holds certbot's own state: the ACME account key and the
certificate lineage, so a rerun renews rather than registering a fresh account every boot.
`qits-maven-cache` is kept by `--with-data-volumes` too, and named in the keep list rather than left to that rule: it is a cache of third-party jars
from Maven Central, not this platform's data, and re-fetching the dependency world on every
re-bootstrap is what got this host throttled. `--with-volumes` still takes both.

It sweeps **both** deployer label namespaces — the current one and the retired qits-cd's — because
taking a platform that was never bootstrapped since the merge-back off a machine is what unwrap is
for, forever.

    qits-bootstrap order --wrapper <qits-qits checkout>   # read-only: the order the repositories declare

`order` changes nothing (qits-3). It reads every submodule's manifests, `release.yml` and
`deployments.yml` through `qits-bootstrap-graph` and prints what to push, what to replay and the
deploy order (`BootOrder`, with the cutover reasons in `CutoverRules`) — exactly what the boot's
`plan-train` phase plans from its own checkouts. There are no hand-kept lists behind it any more:
which repositories the platform has is the wrapper's `.gitmodules`, and what each one is to the
boot is what it declares. `BootOrderEstateTest` asserts the derivation over the
`src/test/resources/estate/` fixture, which `src/test/resources/estate/refresh.sh <wrapper>`
regenerates.

**The header's total is provisional until `plan-train` has run.** Everything up to the train is
planned before the first phase; the train's phases — `push-<name>`, `release-<name>`,
`deploy-<name>` — are planned by `plan-train` once `sources` has cloned what they are read from,
and the total grows by them when it runs.

## Running it

On any machine with Docker (its buildx plugin included, as Docker CE installs it) and git, and with
nothing of the platform:

    git clone https://github.com/QuicklyIterateTheSoftware/qits-bootstrap-cli.git
    ./qits-bootstrap-cli/bootstrap.sh                     # bootstrap
    ./qits-bootstrap-cli/bootstrap.sh unwrap --dry-run    # any mode or flag below

Run it from the directory that holds `.env`: the clones, the log and, on a bare machine, the wrapper
land there. In a wrapper checkout the script is
`components/qits-bootstrap/qits-bootstrap-cli/bootstrap.sh`.

`bootstrap.sh` builds the CLI in a container (`docker/Dockerfile.bootstrap`), takes the program and a
JDK out of that build into `target/launcher`, and starts the launcher with them on the host. The JDK
is a glibc one, so this does not work on an Alpine host. An unchanged checkout builds from Docker's
cache.

**That build reaches public addresses only** (qits-4814). The pom needs jars that only the platform's
registry serves, and that registry is private, or gone when the platform is. So
`docker/cold-build.sh` first builds `qits-bootstrap-graph`, `qits-containers-driver` and
`qits-id-core` from their repositories on GitHub, at the release tags the pom pins, and then the CLI,
without its test dependencies. The release gate runs the same script with an empty Maven repository.

The native binary, for a workstation that has the platform's registry — running it needs no JDK:

    sdk env                                  # .sdkmanrc names the GraalVM; sets JAVA_HOME
    ./mvnw package -Dnative -DskipTests
    ./target/qits-cli-bootstrap-*-runner bootstrap

Without sdkman, name the GraalVM by hand instead of the first line:

    JAVA_HOME=$HOME/.sdkman/candidates/java/25.0.2-graalce ./mvnw package -Dnative -DskipTests

Without the platform's registry, `docker/cold-build.sh -Dnative` makes the same binary with the same
GraalVM.

Copy that one file wherever it is wanted. The build takes about half a minute and the binary is
roughly 45 MB.

A plain `./mvnw package` makes **no jar**: only `docker/cold-build.sh` does, for the payload image and
`bootstrap.sh`. While working on the CLI itself, the loop is the tests and dev mode:

    ./mvnw clean verify
    ./mvnw quarkus:dev -Dquarkus.args="unwrap --dry-run"

Dev mode and the binary behave the same, live display included: JLine is pinned to its `exec`
terminal provider, which shells `/bin/stty` rather than calling libc, because the providers that
call libc do not survive being compiled into a native image. One process per terminal, on a program
that already shells docker and git for a living.

**Every docker call goes through qits-containers-driver** (qits-2212), the library the platform's
own docker callers use. The argv comes from its builders — `DockerArgv`, `SwarmArgv`, `ComposeArgv`
and `HostRunArgv` over a `HostRunSpec` for every `run`/`create` — which belt each name, volume,
mount, image and label, so a name read back off `docker ps` can never be taken for a flag. Every
process, git included, runs through its `ContainerProcess.stream`: this program keeps the masking,
the ANSI cleaning, the capture and the run log, and the library spawns, feeds stdin, enforces the
deadline and kills and reaps the child on an interrupt. The launcher's attached payload run is the
one process spawned directly, because it hands its terminal on; its argv is the library's too.

It runs **in a container on `qits-net` and `qits-private`**, with the host's docker socket
mounted. Every address it dials is a wire alias — `prod-qits-artifacts:8080`,
`prod-qits-platform-mirror:8080`, `prod-qits-githost:8080`, the postgres alias on 5432,
`prod-qits-idp-goservice:8080`, qits-system and qits-deployments — and the run joins both networks
itself, in the `network` phase, before it dials anything.

**Two networks, because nearly every application is `exposure: private`** (qits-2811). idp,
certificates, projects, workspaces, events, mirror, artifacts (the registry), githost, containers,
system and deployments all say so in their `deployments.yml`, and the deployer puts a private
service on `qits-private` — an encrypted, attachable swarm overlay — and NOWHERE else. So from the
first seed deploy on, a private application's alias answers only on `qits-private`:

- **The payload container** is on `qits-net` (the seed edge and the database stay there) and on
  `qits-private`. The `network` phase ensures `qits-private` with the deployer's own flags
  (attachable, `--opt encrypted` from birth) and connects the container; "already attached"
  counts as success, as for `qits-net`.
- **Every seed twin of a private application joins both networks**, the seed deployer included,
  so twins still on `qits-net` and successors already on `qits-private` reach each other through
  the whole seed window. The seed edge and the database stay on `qits-net` only.
- **Private applications stay on their aliases for the whole run.** Seed health, githost pushes and
  repository PUTs, qits-system's doors, the deployer — all keep their aliases, resolved over
  `qits-private`.
- **A private host's PUBLIC name is not reachable from this container.** `system.qits.<domain>`
  and its siblings resolve to addresses on the private network. A container on this host reaches
  them only by resolving through **qits-dns's VIP** on `qits-private` (`PrivateEdgeResolvers`; the
  resolver edges are retired, qits-3261). The payload's
  own resolv.conf was fixed before qits-dns existed, so the boot never dials those names itself.
  What dials them is what the boot STARTS after `seed-deploy-dns`, each created with
  `--dns <vip> --dns <upstream>…` (the upstreams from the payload's `# ExtServers:` line, less
  loopback, the VIP and every `qits-private` address):
  - **`names-ready` probes every private host from a short-lived helper** —
    `docker run --rm --network qits-private --dns <vip> --dns <upstream>… --entrypoint java
    <payload image> -cp /opt/qits/app/* …HttpProbe <url>…`, the payload image's own JVM and trust
    store, so "served" means what it always meant. It first waits, from the same
    `QITS_EDGE_READY_TIMEOUT` budget, for qits-dns to answer the lookup. A **421** — a service
    refusing a host it does not serve — is never served.
  - **`target-runner` starts this host's runner the way qits-2775 starts its successor**:
    `docker create` with the install line's contract plus the `--dns` list, then
    `docker network connect qits-private <id>`, then `docker start <id>`. No qits-dns, no
    runner: the phase fails naming what is missing, and never starts a bridge-only runner.
- **The host's dockerd** pulls and pushes `registry.qits.<domain>` and `mirror.qits.<domain>` by
  name. Until `seed-deploy-artifacts-goservice`, the registry's name is the seed registry on this host's 443
  (`dns-records` writes it). After that both names are private, and the daemon reaches them only
  through this host's `qits0` node tunnel, held by qits-gateway. **`host-join` joins it** (qits-2830), right
  after `target-localhost` has settled the target's id and before `target-runner` or the train
  pulls anything — see phase 80 in "What it does, in order".

**The latch is kept, and today it moves nothing.** Every platform call to a PUBLIC application may
go through the public edge, `https://<label>.qits.<domain>`, once `names-ready` has proved that
name; until then, and for a private application always, the run dials the alias:

| phase | until | qits-ci, qits-projects, the idp, qits-artifacts | how it authenticates |
|---|---|---|---|
| before the edge is ready | `names-ready` passes | their wire aliases (`<env>-qits-<app>:8080`), over `qits-private` once each is deployed — the store's PUSHES go to `https://registry.qits.<domain>` as soon as `registry-ready` proves that name's certificate, before the first image push | the bootstrap's own bearer |
| after the edge is ready | the end of the run | the same aliases: all four are private, so the latch records their names as proven and moves none of them. A public application's label would move to `https://<label>.qits.<domain>` | the bootstrap's own bearer |

**The signal is the `names-ready` phase passing**, and nothing weaker: it asks each name over HTTPS
with the JVM's own trust store — a private one from the helper above — so a pass is a certificate
this program trusts AND a route the edge serves; the edge's own health on its alias would prove
neither. A pass latches `Boot.addresses` (`EdgeAddresses`) for the labels it proved, and only a
public application's label then leaves its alias, never to return. Without `QITS_DOMAIN` there is
no public name, and the latch refuses naming it (the boot already refused up front). Three things
are never routed at all: **qits-deployments**, whose name is projected only by its own self-update
at the end of the train; **qits-system's targets doors** (every call there presents the
bootstrap's own bearer alone, qits-1333); and **git pushes** to qits-githost, whose address
`Boot.gitUrl` decides. All three are private and stay on their aliases.

**The seed pullers' docker credential is for the PUBLIC names, and each puller writes its own
now** (qits-2266). The deployer and qits-system each write their own `config.json`
under `/tmp/qits-docker` at boot, from the `QITS_RESOURCE_IDP_CLIENT_ID`/`_SECRET` pair the seed
stack already hands them, with entries for `registry.qits.<domain>` and `mirror.qits.<domain>`, the
names each of them pulls by (the deployer qualifies every image as
`registry.qits.<domain>/qits/<app>:<version>`) — the same pair each deployed successor writes for
itself, so nothing changes at the self-update. No machine name is written into any credential, and
the edge answers none any more (qits-1433). The bootstrap configures no registry mirror or
credential in `qits-buildkitd` at all — a seed build resolves nothing from a registry.

**Every image push goes to `registry.qits.<domain>`, and only once that name answers over a
certificate this host trusts** (owner ruling 2026-11-05; qits-3273). No edge is involved:

1. `acme-dns-secret` puts the Hetzner token in a content-named swarm secret, and `seed-tls` makes the
   `qits-certificates-seed-tls` volume and gives it to uid 1001.
2. `registry-tls-handoff`, right before the seed stack: the seed registry publishes 443 from its
   first start. A bootstrap ingress serving the progress page over TLS (`PUBLIC_TLS`) gives 443 up
   and keeps serving the page on port 80; in the other modes it never held 443.
3. The seed stack starts **qits-certificates as the writer**. It creates the platform CA on the
   `qits-certificates-ca` volume (the name its seed deploy mounts too), serves a TEMPORARY
   certificate for the platform's names at once (14 days, signed by the platform CA), and orders the
   Let's Encrypt one over DNS-01, calling Hetzner directly with the swarm-secret token
   (`hetzner-token-file`, `hetzner-api-url=https://api.hetzner.cloud/v1/`). qits-egress is not in
   the seed, so the seed cannot go through it. It writes what it serves to
   `qits-certificates-seed-tls` (`export-dir`): the temporary pair first, the real one when it lands.
4. The seed **qits-artifacts** serves `registry.qits.<domain>` on 443 itself (direct ingress, every
   method behind the idp gate), from that volume, read-only. It reloads the files every minute.
5. `dns-records`, after `store-seed`: the bootstrap creates `node.<domain>` and the
   `registry.qits.<domain>` CNAME where they are missing, then reads the Hetzner zone, never a
   resolver, until both are listed.
6. `docker-anchor`: reads the platform CA from qits-certificates (`GET /certificates/api/anchors`,
   PEM, open to all) and writes it to `/etc/docker/certs.d/registry.qits.<domain>/ca.crt` on the
   host. Docker adds it to the public roots for that host only, so the file is harmless once the
   real certificate is served. This run trusts the same CA from then on.
7. `registry-ready`: `https://registry.qits.<domain>/v2/` must answer over a certificate that chains
   to a public root OR the platform CA, bounded by `QITS_EDGE_READY_TIMEOUT`. ACME off or staging is
   refused at once: a staging certificate chains to neither.
   On a rerun with the registry already deployed, nothing holds 443 for it any more and qits-dns
   writes its name: `registry-tls-handoff` and `dns-records` stand aside, and this phase asks through
   the `qits0` tunnel, which it joins first when it is down.
8. `images-publish` and `seed-images-publish` push there, with the commissioned `bootstrap-publish`
   client in HTTP Basic; the registry's own docker realm turns it into a bearer at the idp.
9. The seed deploys pull the same name. The registry's own seed deploy waits until `host-join`: it
   reaps the twin that held 443, and from then on the host pulls through its `qits0` tunnel, where
   qits-dns resolves the name to the deployed registry (`registry-tunnel` proves it).

**You still run it on the host, and it puts itself in there.****You still run it on the host, and it puts itself in there.** See
[Two halves, one binary](#two-halves-one-binary): started outside a container it preflights docker,
builds `docker/Dockerfile.bootstrap` into a payload image tagged by its own content, runs itself
inside it and relays the exit code.

It also **finds the wrapper by itself**. This CLI is a submodule of it, so running from anywhere in
the checkout is enough: the working directory is walked upwards for the first `.gitmodules`
declaring the qits submodules. The test is which REPOSITORY that file declares, never which
directory it sits in, so a wrapper grouped by archetype (`services/qits-artifacts`) and one grouped
by component (`components/qits-artifacts/qits-artifacts-goservice`) are both found — and the CLI's own
checkout is looked for at `components/qits-bootstrap/qits-bootstrap-cli`,
`components/qits-bootstrap/qits-cli-bootstrap` and `cli/qits-cli-bootstrap` alike, newest first so
a half-pulled wrapper builds what it just moved to. `QITS_WRAPPER_DIR` (or `--wrapper-dir`) still
wins, and preflight prints which of the two happened. The container is told the answer rather than
walking for it again.

**Where each repository sits is read, never derived.** The wrapper's own `.gitmodules` says, and
each entry is matched by its name, by its path's last segment and by the repository its url names —
so a wrapper that has been reorganised, or one carrying an entry named for a rename that has not
happened, is followed rather than missed. The name-derived layout in `PlatformModel.repoPath` is
the fallback for a machine that has no wrapper yet. A repository the wrapper DECLARES whose
directory holds no checkout, while its siblings do, stops the boot with
`git submodule update --init <path>` rather than quietly cloning the org's last push.

And when there is no wrapper at all, it **clones one**. A bare machine has no checkout to run from
and no platform git host to clone one from — this run is what creates that host — so the wrapper
comes from the GitHub org, anonymously, into the working directory: `<cwd>/qits-qits`, made by the
`wrapper` phase, owned by whoever typed the command, and there to rerun from afterwards. Its
submodules are deliberately left uninitialised; the `sources` phase clones every platform
repository from the org anyway, so initialising them would clone the platform twice. A wrapper
that IS there is skipped, never refreshed: the sha it stands on is the operator's decision.

A clone or a refresh that the network loses is tried four times, 15 seconds apart. A repository that
is not there or asks for a login is not: the run stops, names it, and says that it may be private. A
clone is made beside its place and moved there when it is whole, so half of one is never taken for a
checkout.

What it needs to run: a reachable docker daemon, roughly 4 GB of RAM free per native build it
starts (each bootstrap build is capped to 2 CPUs and 4 GB; at most two may run), and reach to quay.io, registry.access.redhat.com, docker.io, Maven Central and npm — no
phase before the idp resolves through the platform's mirror, which is not running yet. **Nothing else**: git, the compose plugin (unwrap still
takes a pre-swarm platform down with it), `stty` and the CLI's own binary are in the payload image,
which the run builds for itself. What it needs to build:
the GraalVM `.sdkmanrc` names for the binary, any JDK 25 for the tests.

Cost, honestly: every seed image and every pipeline run is a cold GraalVM native build with no
maven cache. The first run is measured in hours. Reruns skip what exists —
`QITS_SKIP_BUILD=1` for the seed, and unchanged repositories push up to date and trigger nothing.

**The command is `qits-bootstrap`, and a workstation configured before that rename has to be
repointed.** A login done under the old name left `credential.helper '!qits git-credential'` behind,
which names a command that no longer exists — Git reports the helper as missing rather than falling
back to anything. Say it once more with the new name:

    git config --global credential.helper '!qits-bootstrap git-credential'

## Configuring it

Copy `.env.example` to `.env` in the directory you run from and edit. Quarkus reads `.env` as an
environment source, so every knob is also an ordinary environment variable under the same name —
the same names the shell port, `qits-local-up.sh`, read:

| knob | default | what it is |
| --- | --- | --- |
| `QITS_WRAPPER_DIR` | detected | the wrapper repository whose checkouts are the sources, and where the stack file and `.qits-bootstrap.env` land — found by walking up when unset, and cloned into `<cwd>/qits-qits` when this machine has none |
| `QITS_SRC` | `.qits-bootstrap-src` | where those checkouts are cloned to |
| `QITS_ORG_URL` | the GitHub org | where a repository with no local checkout is cloned from — the wrapper included, on a cold start. Read anonymously |
| `QITS_PORT` | `8080` | **the host's ONE HTTP port**, bound by qits-platform-edge in swarm INGRESS mode beside its 443. The registry, the mirror and the git host are not reached on it: they are `registry.qits.<domain>`, `mirror.qits.<domain>` and `githost.qits.<domain>` on 443, over the edge's real certificate. The CLI dials the edge's alias instead |
| `QITS_GIT_HOST_PORT` | `8083` | qits-githost's old host port. **Nothing publishes it any more** — neither the seed, which comes up inside the stack, nor the deployment. A person clones and pushes at `https://githost.qits.<domain>/git/<projectId>/<repo>.git` through the edge, where every method needs a bearer, reads included. The knob stays because this is the number to reopen by hand while an edge is being repaired. Nothing in the CLI dials it; every phase that pushes runs inside a container on qits-net |
| `QITS_DOMAIN` | unset | **the domain this platform serves, and REQUIRED: a boot without one is refused before anything runs (exit 2).** The platform addresses its services by subdomain, and CI reaches it only through its public names (`https://ci.qits.<domain>` and so on), so a boot without it could never pass. qits-certificates holds its certificate (temporary first, Let's Encrypt when ordered) and the seed registry serves `registry.qits.<domain>` on 443 with it. **The zone must exist at Hetzner**; the bootstrap writes `node.<domain>` and the registry's CNAME, and qits-dns the rest (see "The zone is qits-dns's" below). Lowercase, at least two labels, no trailing dot; a bad value stops the run before anything is built. `--domain` is the same knob for one run. **CI is why it is required, from qits-515 on**: the internal step-address plane is gone, and qits-ci now composes every address a step or a runner is told from this variable alone — unset, it hands out none, launches no step (`LAUNCH_FAILED EDGE_PLANE_UNCONFIGURED` on every run) and the runner register door answers 503. A step on the platform host used to reach those composed public names directly through the host's NAT hairpin (measured 2026-09-30). That ended when ci, system, the idp and the registry went `exposure: private`: their names now resolve to the private edge, which a container reaches only through the resolver edge's VIP on `qits-private` — how the runner and every lease it starts are created (qits-2775, qits-2811) |
| `QITS_PUBLIC_IP` | unset | **this host's public IPv4 address, and mandatory beside `QITS_DOMAIN`.** `dns-records` writes `node.<domain>` as an A record holding it, and qits-dns gets it as `QITS_EDGE_DNS_NODE_ADDRESS`; every public name is a CNAME to that record. The run cannot learn it, because it is a container behind a NAT. Four dotted octets, no leading zeros; a hostname is refused. `--public-ip` for one run |
| `QITS_ACME_MODE` | `staging` | **which Let's Encrypt directory qits-certificates orders from**: `staging`, `production` or `off`. **A bootstrap refuses anything but `production`, before it starts**: this host's runner and docker accept a public certificate or the platform CA's temporary one, and a staging certificate is neither — see phase 68. `--acme-mode` for one run |
| `QITS_ACME_EMAIL` | `hostmaster@<domain>` | **the ACME account's contact**, where Let's Encrypt sends expiry warnings if a renewal ever stops happening. Derived rather than defaulted: `hostmaster` is the convention for the role that answers for a domain, so a platform with a domain has a working contact without a second knob to fill in. Set it when the mail for that domain is not read. `--acme-email` for one run |
| `QITS_DNS_HETZNER_TOKEN` | unset | Hetzner Cloud token for the domain's zone. Two holders (see "Two holders of the token"): the **seed** qits-certificates reads it from a swarm secret and calls Hetzner directly, and the masked deployer setting `QITS_EGRESS_SECRET_HETZNER_DNS` gives it to **qits-egress** for every deployed caller. The bootstrap also reads the zone with it (`dns-records`, the closing report) and never prints it. Required with ACME on; keep it out of source control |
| `QITS_DNS_HETZNER_SECRET` | unset | Name of an existing Swarm secret holding the Hetzner token, for repeat bootstraps; when set, the bootstrap verifies it and mounts it into the **seed** qits-certificates instead of creating one. qits-egress's setting needs the value, so with ACME on a run that has the secret name and no `QITS_DNS_HETZNER_TOKEN` is refused at preflight |
| `QITS_SKIP_BUILD` | `0` | 1 = the seed images and the daemon binary exist; skip to the stack deploy and the pushes |
| `QITS_SHIP_MAINS` | `0` | **ignored**, and kept only so an old `.env` does not fail a boot. It built and deployed the local mains instead of RESTORING each deployable's and publisher's newest release tag. A deployment is `qits/<app>:<version>` now and an unreleased main has no version, so there is nothing to point at — and honouring the build half alone would seed from main beside deployments of the last release, which is the Flyway mismatch the restore exists to prevent. A run that sets it is warned in the `sources` phase. Deploying your commit means cutting a release request in qits-projects |
| `QITS_HOST_OOM` | `1` | 0 = leave this host's answer to memory pressure alone. On, the `host-oom` phase installs `systemd-oomd`, writes its two slice rules and the omit list, and makes an 8G `/swapfile` where the host has neither swap nor one already — so a squeeze kills one workload instead of hanging the machine. Off is for a node whose memory policy somebody else owns |
| `QITS_HOST_BBR` | `1` | 0 = leave this host's TCP congestion control alone. On, the `host-bbr` phase loads `tcp_bbr`, writes `/etc/modules-load.d/qits-bbr.conf` and `/etc/sysctl.d/90-qits-bbr.conf`, and sets `net.ipv4.tcp_congestion_control=bbr` on the running host — so a send survives a lossy route, where cubic collapses. Every container created afterwards inherits it. A sysctl file applied after ours that sets a different value is named, never edited. Off is for a node whose network tuning somebody else owns |
| `QITS_MACHINE_AUTH` | `1` | machine-token enforcement for release, deployments and artifacts |
| `QITS_PUSH_TOKEN` | `local-dev` | the git host's push token — the documented escape hatch, not a secret |
| `QITS_DEPLOY_TIMEOUT` | `3600` | seconds to wait per application deployment |
| `QITS_RELEASE_TIMEOUT` | `3600` | seconds a qits-release request may stand still before the run stops. It is not a limit on the whole request: that is waited for, up to 12 hours, while its state or its step changes. A running step has 125 minutes, because qits-release ends one after at most two hours |
| `QITS_MAINTENANCE_TIMEOUT` | `900` | seconds a consumer's request waits for qits-maintenance to list what its producers released earlier in the train |
| `QITS_HEALTH_TIMEOUT` | `120` | seconds to wait per seed service |
| `QITS_EDGE_READY_TIMEOUT` | `1800` | seconds the `names-ready` gate waits for qits-dns and then for the platform's names to serve what this host's runner dials — over the certificate qits-certificates orders; `target-localhost` waits for qits-dns with the same bound, `host-join` for this host's `qits0` tunnel to reach the tunnel's resolver, and `target-connected` for the target to connect |
| `QITS_POLL_INTERVAL` | `10` | seconds between polls |
| `QITS_ENV_NAME` | `prod` | the environment. It is the **platform environment** — the one tier every release enters at, and the one the platform plane is deployed into — and it is inside every wire alias, every deployed container name and every idp client id. There is no deploy ref beside it. `--platform-env` is the same knob for one run |
| `QITS_IDP_CLIENT_<ID>_SECRET` | generated | pin the BOOTSTRAP's own idp client secret instead of generating it — `<ID>` is `<env>-qits-bootstrap`, the one credential this program still holds. Every other client is created against the running idp and its secret is kept in qits-deployments' registry, so there is nothing here to pin |
| `QITS_PG_SUPERUSER_PASSWORD` | generated | pin postgres' superuser password. 16–64 hex, because it is assembled into SQL that cannot be parametrized. It applies at initdb only, so on an existing cluster the value in `.qits-bootstrap.env` is the only way in |
| `QITS_PG_DEPLOYMENTS_PASSWORD` | generated | the same, for the deployer's own role. This one converges on every rerun |
| `QITS_PG_DEPLOYMENTS_EVENTSTREAM_PASSWORD`, `QITS_PG_CI_PASSWORD`, `QITS_PG_CI_EVENTSTREAM_PASSWORD`, `QITS_PG_PLATFORM_IDP_PASSWORD`, `QITS_PG_EVENTS_PASSWORD`, `QITS_PG_ARTIFACTS_PASSWORD`, `QITS_PG_PLATFORM_MIRROR_PASSWORD`, `QITS_PG_GITHOST_PASSWORD`, `QITS_PG_GITHOST_EVENTSTREAM_PASSWORD`, `QITS_PG_CONTAINERS_PASSWORD`, `QITS_PG_CONTAINERS_EVENTSTREAM_PASSWORD` | generated | the same, for the core seed services' databases — the deployer's outbox among them, because the eventstream library's Flyway lineage needs a database of its own. Created once and never altered again: the deployer's resource registry owns them from the first pipeline deployment on |
| `QITS_TUI` | `1` | 0 = plain output even on a terminal |
| `QITS_WEB` | `1` | 0 = no browser view; the HTTP server never binds |
| `QITS_WEB_PORT` | `8480` | the browser view's port |
| `QITS_WEB_HOST` | `0.0.0.0` | who can reach the view — the host side of the publish (WSL2 browsers need non-loopback); `127.0.0.1` keeps it off the LAN |
| `QITS_TAIL_LINES` | `2000` | lines of the running step kept for the body |
| `QITS_EVENTS_FEED` | `1` | 0 = do not follow the platform's own events beside the step's output |
| `QITS_LOG_FILE` | `qits-bootstrap-cli.log` | the full log of every command |

`--wrapper-dir`, `--skip-build`, `--ship-mains`, `--no-tui`, `--platform-env` and `--domain` answer
the same questions for one run.

Two names in that spelling are **not yours to set**: `QITS_IN_CONTAINER` and `QITS_WEB_BIND`. The
launcher sets them for the payload and nobody sets them by hand — see below.

`--platform-env <name>` is for a FIRST boot. Bootstrapping over a platform whose environment has
another name is **refused**, not honoured as a rename: the name is inside every wire alias, every
deployed container name and every recorded idp secret, so a PATCH would leave the platform running
as `<old>-qits-*` while every generated file addresses `<new>-qits-*`. The phase names what stands
there and points at `unwrap`. Moving the plane on a live platform is a PATCH on the deployer's
`pd_environment.platform`, with the undeploy and redeploy that implies, and nothing here does it.

**An environment may not be named after a project, and a project may not be named after an
environment** — not because either would misroute, but because neither name can then be told from
the other. The edge reads a host RIGHT TO LEFT, `<app>[.<env>].<project>.<domain>`, every label
inside the one to its right: the domain holds projects, a project holds its environments, an
environment holds its apps. The project label is mandatory, so the reading is positional and a
label's meaning comes from where it sits — `ci.<env>.<slug>.<domain>` is that project's ci
and nothing else can take the name. What is left is a pair of names a person cannot read apart, and
creating a new environment into that collision is refused here, on the create arm only, because an
environment row that already stands is a platform already running under that name and refusing its
rerun would strand rather than repair it. The other direction is closed at the source:
qits-projects is handed `QITS_PROJECTS_RESERVED_SLUGS` and refuses every name on it.

**That list is the environment name plus every label this platform publishes** — `registry`,
`idp`, `edge`, `ci`, `artifacts` and the rest, derived by `PlatformModel.reservedSlugs`
from the deployables' own browser labels and the edge's three configured apps, environment first and
the labels sorted. The service labels are there for the same reason the environment name is: an app
label and a project slug are read at different positions, so a project called `registry` routes
perfectly well — it is simply a name people will read as the registry's. Nothing misroutes; the slug
is refused because the moment it is created is the last moment it can be changed. Both generated files carry the value,
and it is derived rather than written so an application this bootstrap gains reserves its own label.

`--domain <domain>` and `--public-ip <ipv4>` are checked before the payload image is built, because
both values leave this machine: they become a certificate request to Let's Encrypt and the records the
edge writes at Hetzner, and a rerun with the spelling fixed undoes neither. A run without a domain is
refused, and so is a domain without an address.

**The zone is qits-dns's (qits-2292, qits-2293, qits-3256).** The domain's zone must exist at
Hetzner, and the only DNS inputs are the token (`QITS_DNS_HETZNER_TOKEN`) and the address
(`QITS_PUBLIC_IP`). In the seed window the bootstrap itself creates the two records `dns-records`
waits for, in qits-dns's shape; qits-dns adopts them and writes the rest through qits-egress once the
train deploys that. `deployment-settings` writes `qits-dns QITS_DNS_ZONE_MODE=write` on every boot
and `qits-dns QITS_EDGE_DNS_NODE_ADDRESS=<QITS_PUBLIC_IP>` with a token.

**Two holders of the token (qits-2618, qits-3273).** The **seed** qits-certificates reads it from a
swarm secret and calls Hetzner directly, because qits-egress is not in the seed. Every **deployed**
holder (qits-certificates, qits-dns) holds no token: they call qits-egress's `hetzner` route with
their own bearer, and qits-egress injects the masked row `QITS_EGRESS_SECRET_HETZNER_DNS`. The
bootstrap's own zone reads (`dns-records`, the closing report) keep their copy: they run here.

**The public certificate** (qits-3273). qits-certificates is the writer from its first start:
`deployment-settings` writes `QITS_CERTIFICATES_ACME_WRITER=true`, `_MODE` and `_EMAIL` (and
`_ADDITIONAL_NAMES` with `QITS_ACME_EXTRA_SANS`), so its seed deploy is the writer too and takes over
the store and CA the seed made. No edge row is written and no edge is built or deployed.

**Nothing is deployed before the Let's Encrypt certificate is held** (`certificate-ready`,
qits-4836). The deployer reads the certificate over TLS at `certificates.qits.<domain>`, which the
seed qits-certificates answers as a network alias, and it trusts public roots only; so do the
services it deploys, the runner and the node mirror. The deployed qits-certificates finds the
certificate on its volume and orders nothing. The phase waits up to `QITS_EDGE_READY_TIMEOUT`, and a
certificate from an earlier run passes at once. After a failed order it restarts the service for a
new one, at most twice. A Let's Encrypt rate limit or a DNS token that Hetzner refuses fails it at
once. Either way the failure is the service's own words.

**No wildcard is needed, and none should be created.** A wildcard beside the exact records is
the mixed zone behind the qits-2273 and qits-2280 outages; delete any that a past bootstrap told you
to create. A project created later gets its CNAME from qits-dns, with no dns step.

**The bootstrap waits for the records rather than looking them up.** `dns-records`, the phase straight
before `registry-ready`, polls the Hetzner API
(`GET /v1/zones/<domain>/rrsets?label_selector=qits-exposure=public`, every page) until `node` A holds the given address and `registry.qits` is a
CNAME to `node.<domain>.`, bounded by `QITS_EDGE_READY_TIMEOUT`. It makes no DNS lookup: a lookup
before the record exists caches NXDOMAIN for the zone's negative TTL (an hour on wohlben.eu), which
would stall `registry-ready` long after the record arrived. On a timeout, the phase names what the
zone holds. The closing report's `dns:` lines read the zone
back (the public and private RRSets, counted and named) and say whether `node.<domain>` and
`idp.qits.<domain>` resolve to the given address — a mismatch is a line there, not a failed boot.

**The private names before qits-dns** (qits-3261). qits-dns resolves through the host's public
resolvers, and it reads the event log only with a bearer from `idp.qits.<domain>`, from
`events.qits.<domain>`. The services seed-deployed before it have no `--dns` either, until the train
deploys them again, and qits-dns itself writes nothing before the train deploys qits-egress. So the
run writes the names of the `exposure: private` applications before `seed-deploy-dns` and of the
three later ones that those call (`SeedRecords`: idp, certificates, projects, workspaces, events,
githost, system and release). `seed-names`, before the first seed deploy, writes each with the
address of the seed service that answers then, because a resolver keeps "no such name" for up to an
hour (qits-4838). Each `seed-deploy-*` of one of them writes the VIP its service then has. After each
write the run asks the zone's own name servers until all answer the new address, and after a change
one TTL more, so that the next deployment never meets the old one. A record is `<host>.qits` A with
the VIP on `qits-private`, `qits-exposure=private`, TTL 60. That is the record qits-dns writes
itself, so it adopts it with no change. A record with another value, label or TTL is corrected, an owned CNAME at the name is
replaced, and an unlabelled one is left alone with a warning. What the zone holds is read from the
Hetzner API, as `dns-records` does.

**How the certificate is ordered.** qits-certificates orders the Let's Encrypt certificate itself,
over DNS-01, with the Hetzner token: the seed directly, the deployed service through qits-egress. It
keeps the certificate and the ACME account key in its own store (`qits-certificates-ca`, under
`/work/ca/public`) and renews it there. Until the real certificate exists, it serves a temporary one
signed by the platform CA, which every platform container already trusts. The deployer hands each
`tls: wildcard` service the certificate qits-certificates holds; a service with
`certificate_reload: memory` takes a new one without a restart. The seed qits-certificates also
exports what it serves to `qits-certificates-seed-tls` (`current/tls.crt`, `current/tls.key`), which
the seed registry and the bootstrap ingress read. Nothing writes `qits-edge-letsencrypt` any more.

`QITS_ACME_MODE` (`staging` or `production`) becomes qits-certificates' `_MODE`. A bootstrap needs
`production` from the start: this host's runner trusts no staging root. `QITS_ACME_EXTRA_SANS`
(or `--acme-extra-san`, repeatable) adds names outside the derived wildcards, as
`QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES`; a name outside the domain is refused before the run.
qits-certificates retries a failed order after 12 hours or at a restart, which is why
`certificate-ready` restarts it.

## Two halves, one binary

The phases only ever run on `qits-net`, and you only ever type one command. Started with no
`QITS_IN_CONTAINER`, the binary is the **launcher**: it preflights what only the host can answer,
builds the payload image, runs itself inside it and returns whatever the run returned. Started with
the marker — which is what the launcher sets — it is the **payload**, and it runs the phases.

    docker daemon: reachable
    swarm: active
    wrapper: /home/dev/qits-qits  (detected from /home/dev/qits-qits/components/qits-bootstrap/qits-bootstrap-cli)
    payload built from: /home/dev/qits-qits/components/qits-bootstrap/qits-bootstrap-cli
    payload image: qits-bootstrap:23105f76262d (built already)
    $ docker run --rm --name qits-bootstrap-cli …

On a bare machine the third line reads `wrapper: /home/dev/qits-qits  (not on this machine yet)`
and the fourth names the clone of this CLI the run was started from — the wrapper's own submodule
is where the image is built from when there is a wrapper, and a checkout of this repository at or
above the working directory (or beside it) is what answers on a cold one.

**One host setting this program does not get from a run's own configuration**, standing
configuration of the machine:

    sudo ip6tables -I INPUT -i lo -p tcp --dport 8080 -j REJECT --reject-with tcp-reset

**No `registry-mirrors` line, and no `insecure-registries` entry for any platform name.** The
bootstrap used to advise `"registry-mirrors": ["https://mirror.qits.<domain>"]`; it gave no cache.
The mirror's vhost wants a credential for every method and dockerd sends none to a mirror, so the
entry was answered 401 and the daemon pulled Docker Hub directly anyway. The payload's preflight asks
the DAEMON what its mirrors are, and when one names `mirror.qits.<domain>` it says so in one line —
the entry gives no cache and can be removed — and never stops or warns. Per-node caching is the node
mirror's (qits-3005).

**The rule is the `ipv6-loopback` phase's**, and the boot installs it rather than asking for it —
whoever started the run. A `*.localhost` name resolves to `::1` first, and swarm's ingress mesh is
IPv4-only: the listener ACCEPTS the v6 connection and never serves it, so curl, docker, git, maven
and npm all hang rather than fail over — a release run's SBOM upload sat there forty minutes on
2026-09-02 and blocked the CI queue behind it, and a CI step's `docker push` timed out the same way
on a cold node on 2026-09-05. The reset makes each client fall back at once, where a DROP would leave
them hanging exactly as the accept does. A host-mode publish never showed this — docker-proxy bound
both families — so it arrives with ingress.

The rule does **not** survive a reboot, which is why every run installs it rather than trusting the
last one's, and it is installed **unconditionally**: the phase runs in the plan's first minutes and
the ingress does not bind that port until the seed stack is up, so a probe-and-repair would find
nothing to do and leave the landmine armed for the run that needs it. `-C` before `-I` is what keeps
a rerun from stacking duplicates. The payload is a container, so it acts on the host through the
daemon — a throwaway `--privileged --pid=host --network host` helper running the host's own
`ip6tables` under `nsenter -t 1 -m -n`. A helper that cannot run STOPS the boot with that one
command, because the alternative is finding out an hour later inside a CI step.

**The host's answer to memory pressure is the `host-oom` phase's, and it is a THIRD host setting
this program owns.** A fresh host has no early OOM killer and no swap, and under pressure it does
not lose a workload — it livelocks. On 2026-09-11 a 16 GB node answered ping and nothing else: ssh
and the provider's console both timed out and the machine needed a hard reset, and the kernel's own
OOM killer never fired, because with swap the host crawls to a halt before an allocation fails.
`oom_score_adj` only orders the kernel's victims once it acts, so it did not help and could not. A
failed CI run or a killed agent is always better than a host restart, and this platform builds, runs
agents and runs workspaces on the machine it serves from.

So the phase writes, through the same privileged `nsenter` helper the ipv6 rule uses:

    apt-get install -y systemd-oomd              # where the unit is missing and the host has apt
    /etc/systemd/system/system.slice.d/50-qits-oomd.conf   ManagedOOMMemoryPressure=kill, 50%
    /etc/systemd/system/-.slice.d/50-qits-oomd.conf        ManagedOOMSwap=kill
    /etc/systemd/system/<unit>.d/50-qits-oomd.conf         ManagedOOMPreference=omit
    8G /swapfile + /etc/fstab, and vm.swappiness=20        where this host has no swap at all

`systemd-oomd` reads pressure stall information per cgroup and kills a LEAF cgroup before the host
stops answering. Docker uses the systemd cgroup driver here, so every container is
`system.slice/docker-<id>.scope` and every build is a sub-cgroup of buildkitd's — which is why the
pressure rule kills the build that grew rather than the daemon that started it. The dwell is oomd's
own `DefaultMemoryPressureDurationSec=20s`. The omit list is `docker`, `containerd`, `ssh` and
`systemd-journald`, and **containerd is the load-bearing one**: every container's shim lives in its
cgroup, so oomd killing it would stop every container on the host at once. `ManagedOOMPreference` is
the only priority knob oomd has — it ignores `oom_score_adj` — and it cannot be set durably on a
docker scope, because those come and go with their containers. A `daemon-reload` is enough to put
`user.oomd_omit` on the running units' cgroups, so neither docker nor containerd is restarted for
any of this.

Everything is written only where it differs, so a rerun is quiet and the service is restarted only
when a drop-in actually changed. **Swap of any kind is enough swap**: an existing one is somebody's
decision about this machine and is left alone, an existing `/swapfile` that is off is left alone
too, and a swapfile is made only where the root filesystem has its size and 8 GB more to spare.
`vm.swappiness` is APPENDED to `/etc/sysctl.d/99-qits.conf` and never written over it — that file is
the host's. Unlike the ipv6 rule, a gap here **warns and the boot goes on**: the platform comes up
without an early killer, it just has a worse hour ahead of it, so a host with no systemd is skipped
and a host where oomd will not start gets the gap named and the commands in the closing report.
`oomctl` lists the two rules on a host that has them. `QITS_HOST_OOM=0` turns the phase off.

**The host's TCP congestion control is the `host-bbr` phase's, and it is a FOURTH host setting this
program owns.** A kernel left at its default runs `cubic`, and cubic reads every lost packet as
congestion: on a route dropping 1–2% a send collapsed to 0.4 MB/s, where `bbr` moved the same bytes
about twenty times faster. BBR models the path's bandwidth and round trip instead of backing off on
loss. Since Linux 4.15 the setting is per network namespace and a NEW namespace copies the host's
value when it is made, so a host that says `bbr` before docker starts hands it to every container.
A container already running keeps its namespace's value until it is recreated; the phase never
reaches into one.

So the phase, through the same privileged `nsenter` helper:

    modprobe tcp_bbr                                       first; no bbr at all = said, nothing written
    /etc/modules-load.d/qits-bbr.conf                      tcp_bbr
    /etc/sysctl.d/90-qits-bbr.conf                         net.ipv4.tcp_congestion_control=bbr
    sysctl -w net.ipv4.tcp_congestion_control=bbr          the running host

`systemd-sysctl` applies the file at sysinit, before `docker.service`. Both files are written only
where they differ. Any OTHER file applied after ours — `/etc/sysctl.conf`, or a `sysctl.d` file under `/etc`, `/run`,
`/usr/local/lib`, `/usr/lib` or `/lib` whose name sorts after `90-qits-bbr.conf` — that sets a
congestion control other than bbr is **named and never edited**: it is a person's decision, and it
would put that value back at the next reboot. One that sorts before ours is overridden by it and is
not named. `net.core.default_qdisc` is left alone: BBR paces in TCP
itself since Linux 4.13 and needs no `fq` under it. Like `host-oom`, a gap **warns and the boot goes
on** — a kernel with no BBR, a value that would not apply, or a conflicting file — and the closing
report prints the commands. `QITS_HOST_BBR=0` turns the phase off.

**Swarm is reported here and repaired inside.** The line above is the state this run started from;
the payload's own preflight is what acts on it. An `inactive` daemon — one in nobody's swarm — is
made a single-node swarm with `docker swarm init`. Every other state is somebody else's answer and
stops the run with the state named: `pending` is a join in flight, `locked` needs its unlock key,
and `active` without the control plane is a WORKER that takes its orders from a manager elsewhere.
It matters because `qits-net` is an **attachable overlay** now: a swarm service cannot attach a
bridge, and a machine that is not a manager can create no overlay. On a host with several
interfaces `docker swarm init` refuses to choose an address to advertise, and the run says so with
the command to run by hand — `docker swarm init --advertise-addr <ip>`. It cannot pick one itself:
it is a container, so the routes it sees are docker's rather than the host's.

**The seed is a docker STACK**, deployed with
`docker stack deploy --resolve-image never -c <file> qits` — `never` because every image in it is a
local `qits/*:latest` tag no registry can resolve. Five things about the generated file follow from
that, each measured on this host rather than assumed:

- **No `name:` key and no `group_add:` key.** Either one refuses the whole file. The stack name is
  the deploy command's argument, and the two socket-holding seed services — the deployer and
  qits-system (since qits-1547) — take the socket's group as their PRIMARY group (`user: "1001:<gid>"`,
  1001 being the images' own user). Their deployed successors get the socket's group from the deployer itself, for the socket
  bind their own `deployments.yml` declares, which is where supplementary groups still work. The
  container orchestrator was a third until it retired (qits-4264). This host's target holds one too, as a plain
  container the bootstrap starts outside the stack — see "This host's target" below.
- **No `container_name:`.** A stack ignores it and names the container
  `qits_<service>.<slot>.<taskid>`. What answers a wire alias is the SERVICE, which resolves under
  `qits_<alias>` and under the bare `<alias>` both — so every address in the file is unchanged, and
  every check that asked `docker ps` for a name now asks `docker service ls`.
- **`restart: unless-stopped` is `deploy.restart_policy`**, and no service asks for an
  `update_config`: swarm's default update order is stop-first, which is the only order these
  services can take — each holds a volume or a host port a second task would collide on.
- **One published port in the whole file.** The edge's, and it is `mode: ingress` — the swarm holds
  the port, so an edge cutover is start-first and its successor pulls its own image through the
  predecessor, which a stop-first door could not do now that every pull goes through it.
  **The byte plane publishes nothing**: qits-artifacts, qits-platform-mirror and
  qits-githost are reached from the host at `<app>.qits.<domain>` on 443 through the edge,
  which authenticates EVERY method on all three names, reads included, since the flip landed on
  2026-08-14. docker does the Distribution spec's Bearer dance — a 401 naming a realm, HTTP Basic
  to that realm, `Authorization: Bearer` back — while maven, npm and git send Basic and nothing
  else, which the edge validates against the same issuer. A machine presents its own service
  client; a person's workstation credential is COMMISSIONED from the idp, and the closing report
  prints the one-liner that asks for one. **The platform's postgres publishes nothing either**: its one consumer was this
  CLI's bootstrap DDL, which dials the wire alias on 5432 like everything else. An operator with a
  `psql` goes in through `docker exec`. No publish binds loopback — neither mode has an ip field.
- **THE DOMAIN IS STATED ONCE, AND NO SERVICE IS HANDED A COMPOSED HOSTNAME.** Both generated
  formats seed the edge's own IdP client (`<env>-qits-edge`) and enable the session gate — and that
  is all they say about browser names. What they render instead is the domain itself, as
  `QITS_DOMAIN`, and **that variable has two writers, exactly as `QITS_ENVIRONMENT` does**: the
  bootstrap states it to every seed service it starts, and **qits-deployments** — which reads it
  into `qits.deployments.platform-domain` — writes it into every container it deploys thereafter.
  The seed half is not optional: on the seed stack qits-deployments is not the deployer, this
  program is, and `qits.edge.domain` defaults to `localhost`, so a seed edge told nothing does not
  fail loudly — it believes the domain is `localhost`, reads every name one tier out and orders a
  certificate for nothing. The deployer additionally carries it in its own settings row, because nothing
  propagates to the propagator. No other application's settings name it: being handed it
  is the point. The upstream postgres image is the one seed container left out, for the same reason
  it gets no observability url and no tier — it is not a qits application.

  **Seven keys were retired to get there, and they are worth naming** because a platform
  bootstrapped before them may still carry their last values: `QITS_EDGE_SESSIONS_CANONICAL_ORIGIN`,
  `QITS_EDGE_SESSIONS_BROWSER_HOSTS`, `QITS_IDP_BROWSER_SSO_CANONICAL_ORIGIN`,
  `QITS_IDP_BROWSER_SSO_BROWSER_HOSTS`, `QITS_IDP_BROWSER_SSO_COOKIE_DOMAIN`,
  `QITS_IDP_WEBAUTHN_RP_ID`, `QITS_IDP_WEBAUTHN_ORIGINS` — plus `QITS_EDGE_ACME_DOMAIN` from the
  TLS fragments. A stored entry is only read when something asks for it, so once no service asks
  the residue is inert and needs no migration. Every one of them was the SAME stated domain read a
  different way, and that is the whole argument: seven values that could go stale independently.
  Two of them did — the edge's return-host list and the idp's drifted apart and sign-in broke on
  the live platform when the `qits` project became env-less.

  **The derivations themselves have not changed, only where they happen.** Names are read right to
  left, `<app>[.<env>].<project>.<domain>`; the edge's door is this platform's project door
  `https://qits.<domain>`; the login is the idp's own host `idp.<env>.qits.<domain>`; the allow-list
  is the project door and a wildcard in front of each door under it, at both depths, because
  `supportsEnvironments` is live data and an allow-list is not a router; the cookie is scoped to
  the parent both sides share; and the WebAuthn relying party stays the bare domain, since a
  credential asserts on the rp id and its children and moving it would invalidate every passkey.
  Each service now works that out from `QITS_DOMAIN` for itself. The edge still strips the session
  cookie before proxying to a machine's own routes, the boot still mints the one-time token the
  first account registers with, and the closing report still tells a person where to log in and
  which host their passkey is bound to — those report values are the only place this CLI still
  spells a browser name, and telling a person is not configuring a service.
- **A rerun deploys a SUBSET by leaving services out of the file**, because `docker stack deploy`
  takes no service list. Nothing is pruned — what the file omits is the deployer's — and a seed
  service whose application the deployer has taken over is removed outright: swarm restarts a task
  whose container was removed, so leaving it standing is a second holder of the alias for good.

**The image is addressed by its content** — a digest of `pom.xml`, `docker/cold-build.sh`, `src/main/`
and the Dockerfile — so a rerun with an unchanged checkout finds it built and starts in a second, and a
changed source is a different image that cannot be run stale by mistake. It is a two-stage build: a
maven stage packages the checkout as a JVM fast-jar, the runtime stage is `eclipse-temurin:25-jre-alpine`
with the docker CLI trio and git. Nothing is copied out of `target/`, so the image builds on a machine that
has never run maven — which is the machine this program is for. Its repository is `qits-bootstrap`,
deliberately outside `unwrap`'s `qits/` image sweep: it is the image a running `unwrap` is executing
from, and keeping it is what makes the next bootstrap start in seconds.

**The payload image is the one build that runs on the host daemon's own builder**, with plain
`docker build`. Everything else this program builds goes to `qits-buildkitd` (below) — but this
image makes the container the phases run in, so it is built before any phase and therefore before
any buildkitd exists. It resolves nothing from the platform's servers.

**The program in it is a JVM fast-jar, not a native binary** (`java -jar
/opt/qits/quarkus-run.jar`). The payload is a one-shot recovery vehicle with no latency-sensitive
path, so it keeps build headroom for the capped native seed builds it orchestrates rather than
spending it on its own; the Dockerfile's header says so. A native build stays available from this
checkout (`./mvnw package -Dnative`) for the host, and it is not the payload's dependency.

The run itself, flag by flag:

| | why |
| --- | --- |
| `--rm --name qits-bootstrap-cli` | one bootstrap at a time, nameable while it runs (`docker logs`), gone when it ends |
| `-it`, only with a terminal | the live display needs a tty; against a pipe it is docker's "the input device is not a TTY", and `UiFactory` falls back to plain lines by itself |
| `-v /var/run/docker.sock:…` | every phase is a docker command against the HOST's daemon |
| `--user <uid>:<gid>` and `--group-add <socket group>` | the clones and the generated files stay the user's own rather than arriving root-owned in their checkout, and git reads those checkouts without "dubious ownership". A plain uid is in no groups inside a container, so the socket's group has to be added |
| `-v <path>:<path>` per state directory | the wrapper (checkouts, `.qits-bootstrap.env`, the compose file), the working directory (`.env`), `QITS_SRC` (the clones) and the log. Mounted at their own path, so a `QITS_*` value means the same file on both sides — and mounted at all because the payload's build contexts and `docker cp` sources are read by the CLIENT, inside. **Only paths that already exist**: docker creates a missing bind source as a root-owned directory, and this run is a plain uid. A wrapper that is not there yet is therefore not mounted — it is cloned inside the container, into the working directory, which is |
| `-w <the launcher's directory>` | `.env` is the same file, and a relative `QITS_SRC` or `QITS_LOG_FILE` lands where it would have on the host |
| `-e QITS_…` by NAME | docker copies each value across, so the postgres passwords and client secrets never reach a command line, the screen or the log |
| `-e HOME=/tmp`, `-e TZ=…` | a uid with no `/etc/passwd` entry has no home, and a container with no `/etc/localtime` logs in UTC while the launcher logs local |
| `-p [<host>:]<port>:<port>` | the browser view, unless `QITS_WEB=0`. `QITS_WEB_HOST` answers who may reach it, and inside a container that boundary is the publish |
| no `--network` | `qits-net` may not exist yet on a cold machine. The run's second phase creates it — as an attachable overlay — and attaches this container itself |

**Exit codes are a contract and pass through untouched**: 2 a phase failed, 1 a deployment never
landed, 0 clean.

## The display

**The header** is where the boot is. One compact line per finished phase (`✓ 18/59 build the seed
image qits/ci:latest (11m02s)`), the running phase with a spinner and its elapsed time, and a count
of what is left with the next one named. Under the running phase, when it is waiting on something
remote, one line saying **what is being polled, what the last poll saw, how long it has been, and
when it gives up**:

    waiting for a deployment row for qits-stt at 3f8ca71 — ci run RUNNING, deployment no row yet
      · 6m20s elapsed, gives up after 1h00m (at 15:42:10)

That line is the point of this program. A bootstrap spends most of its life waiting, and a wait
you cannot see is indistinguishable from a hang.

**The body** is two columns.

    ──────────────────────────────────────────────┬─ platform events ────────────────
    [INFO] Building qits-platform-idp 2026.802…   │ 14:22:01 SCMRelease qits-stt 1.4.0
      ci| [INFO] performing analysis…             │ 14:22:07 BuildSuccessful qits-stt
      pd| Registered qits-observability in prod   │ 14:24:19 SoftwareRelease qits/qi…

**On the left**, the merged stdout and stderr of the step running right now — the maven, docker and
npm output, plus the `ci|` and `pd|` relays — as a rolling tail, repainted on a 250 ms timer.
Everything, tail included, also goes to `qits-bootstrap-cli.log`; memory stays bounded whatever a
build prints.

**On the right**, what the PLATFORM says it is doing, as qits-events published it: one line per
event, with the local clock, the event's name and the most telling thing its payload carries. It
turns a boot from a list of steps into cause and effect — the push, the run it started, the release
it published, the deployment that followed — announced by the services themselves rather than
inferred from whatever phase is waiting.

The feed is a poll every four seconds against `GET /events/api/events` through the edge, on its own
daemon thread, from the moment the boot starts. **qits-events is a service this boot deploys and
redeploys**, so for the first phases it does not exist and later it goes away and comes back; there
is no connect and no disconnect, only reads that answer and reads that do not, and nothing is said
either way. It starts at the HEAD of the log — the feed is what is happening now, not the history a
reseeded platform still holds — and it can neither fail nor slow a phase. `QITS_EVENTS_FEED=0`
turns it off.

The split is fixed for a given terminal width, so the divider does not move under the reader: the
event column is a third of the screen, kept between 36 and 60 characters, and each column's lines
are cut to their own width. **Under 100 columns there is no second column** — half of eighty reads
as neither — and the event pane is dropped rather than the layout corrupted.

**Not a terminal?** A pipe, a dumb `TERM` or `--no-tui` gets plain sequential lines with the same
phase markers and the same wait lines, throttled so an hour-long wait does not bury the log in its
own clock. A line stream has no second column, so the platform's events are interleaved where they
arrived under an `  ev| ` prefix, beside `  ci| ` and `  pd| `.

**A failure** stops the boot, paints the failing tail and the exit code, and says which phase it
was. Exit codes: `0` all good, `1` something warned (a deployment that never landed — the script's
`overall=1`), `2` a phase failed and stopped the run.

## The browser view

The same run, in a browser, through the bootstrap edge from its first phase on the network:

    http://<bootstrap ingress host>:<bootstrap ingress port>

It is printed on the first line of every run. **By default the ingress binds the domain's own ports
instead** (`QITS_BOOTSTRAP_INGRESS_PUBLIC=false` keeps it on loopback), and which of the two public shapes it takes is decided by the
certificate volume rather than by a knob: with the pair a previous seed exported on
`qits-certificates-seed-tls` it publishes `:80` and `:443` and the address is `https://<domain>`, and with
an empty volume — every truly cold host — it publishes `:80` alone, serves plain HTTP and the address
is `http://<domain>`. That third mode exists because a TLS listener with no key on the volume dies
at startup, and the seed qits-certificates exports its first certificate only much later. The page is the terminal display in HTML — the phase
list with the finished ones dimmed, the running one with its elapsed time counting, the wait line,
the pending count — and under it the same two columns, the running step's output beside the
platform's events, each scrolling and sticky at the bottom unless you scroll up. Below 720px they
stack rather than shrink. It costs the boot nothing: the engine appends to a bounded state, and
each connection reads what is new four times a second.

It is not instead of the terminal display, it is beside it: **both** are fed every event, so a
bootstrap started over ssh can be watched from a browser, on a phone, or by someone else. `unwrap`
serves it too.

Three doors, no assets, nothing to fetch — the page is one self-contained file, which matters for a
program whose whole job is that the platform is not up yet:

| | |
| --- | --- |
| `GET /` | the page |
| `GET /events` | the run as it happens: one `snapshot` on connect, then `phase`, `status`, `line`, `ev` (a platform event) and `done` as server-sent events, with a comment every 15s so nothing in the middle calls it dead |
| `GET /state.json` | the same state in one answer, for `curl` |

`QITS_WEB_PORT` remains the supervisor's private port (default `8480`); it is not published.
`QITS_WEB=0` turns the view and therefore its bootstrap-edge route off.

The edge is retained when a worker fails or is retried. Its owner-readable state file (mode and
expiry) is read back by the next worker, and it is removed by the edge's SEED deploy (phase 77) — the end of the
local-build step, before the runner is started and before the first build. The browser view goes
with it: the runner, the release replays and the train, which are hours, are watched in the
terminal and the journal. **A rerun over a deployer-managed edge starts no ingress at all**,
because a second door would bind 80/443 against the
platform's own.

## What it does, in order

Built from configuration at startup, so the count in the header is real. A bootstrap from nothing is 120 phases;
`QITS_SKIP_BUILD=1` drops the seed builds and puts two in their place — the skip gate and postgres —
for 82. Both counts include the two `QITS_DOMAIN` phases, marked below, which every boot has.

**A bootstrap is four steps, in the owner's order, and the phase numbers below are grouped by
them.** (1) Build locally everything the platform needs — phases 1–65, with the temporary bootstrap
ingress serving the progress page the whole time. Every seed build resolves the platform's own jars
and the musl toolchain out of the `qits-maven-seed` volume, never off a server, and **nothing is
published before the idp exists**: no store or mirror is started by hand, and the store is filled
once, by `store-seed` (58), under the commissioned publishing credential. The seed images' CLIENTS
are real too: each is built from its service's webui gitlink against `@qits` packages phase 13
built from their releases, and npmjs (qits-889). **"Everything the platform needs" is literal since
qits-889**: qits-workspaces is a seed service like the rest (33) — since qits-3354 the Go
service qits-workspaces-goservice, a Go build like the git host's, which pins `qits/workspace` in
its `docker/Dockerfile` (`ARG WORKSPACE_IMAGE`) rather than in a pom — and the
images the platform starts workspaces and agents from — `qits/workspace-base`, `qits/workspace`,
`qits/projects-daemon`, `qits/project-agent`, and the `qits` binary and browser base they carry —
are built here too (43–47), from their release tags, every platform-built base taken from this
run's own build. What phase 1 deliberately leaves to phase 4 is `PlatformModel.DEFERRED_TO_PHASE_4`
— qits-stt, qits-observability, qits-orchestrator, qits-public, qits-egress and qits-toggles, which
the train deploys — and `PlatformModel.NOT_BUILT` holds what this boot never releases:
qits-landing-app, which is only read for its pacts, qits-bootstrap-javalib and
qits-workspace-editor-oci. Each entry of both carries its reason, and the closing report prints both
under their own headings. (2) Bring the
platform up as it runs in steady state: the deployer puts each seed-built core application live at
its real release tag through its manual door (phases 67–77), once phase 66 has written this
installation's settings into the deployer's store, and the edge's deployment, last of
them, retires the bootstrap ingress. (3) Start this host's TARGET (79–82), after a gate (78) that
proves the platform's own edge serves what the target dials — and join the host itself to the
private network as that target's node (`host-join`, 80) before anything pulls from a private name. It stays as the platform's own target;
nothing decommissions it. qits-maintenance and qits-release are seed-deployed after it, because
the train needs both. (4) Only then the train: one qits-release request per publisher (83–93), then
one per deployable (94–110), in which the seed-deployed applications are REdeployed from their
release's own image.

**The train's release requests run on this host's target.** Every qits-release step is a lease on
a qits-system target — one container per step, from `qits/build-images/release-tools` (ci-slot plus
the qits-release binary, which the seed builds from its own qits-release image and ci-slot and
pushes with the step images) — so a step is a connected target's or nobody's. That is why qits-system is a
seed service. The target's runner is the normal runner image qits-system pins as a plain
container. A platform whose targets are somebody else's is left alone — see phase 69.

**So a fresh estate ends with ONE runner on its own host, a plain container**:
`qits-system-runner-<id8>-<version>`, created with the install line's container contract on
docker's default bridge plus `--dns <qits-dns VIP> --dns <upstream>…`, joined to
`qits-private`, and only then started — the shape qits-2775 gives the runner's own successor.
qits-system, the idp and the registry are all private, so their names
(`https://system.qits.<domain>`, `https://idp.qits.<domain>`, `https://registry.qits.<domain>`)
resolve through that VIP to each service's own VIP. With no qits-dns the phase fails naming what
is missing. The closing report names the container. The target replaced the
workspaces runner (qits-1535) and the CI runner (qits-1547) this boot used to start: CI runs,
workspaces and, after the desk cutover, the desks of this host are all leases on it.

| | phase |
| --- | --- |
| 1–9 | preflight (docker, compose, the swarm — initialised when the daemon is in none — git, where the wrapper is, and which domain this platform serves); join `qits-net`, the attachable overlay every address after it needs; **install the IPv6 loopback reject for the edge port** — one `ip6tables` rule, in the host's own namespaces through a throwaway privileged helper, unconditionally and idempotently, because every `*.localhost` name resolves to `::1` and the ingress mesh serves IPv4 only; a helper that cannot run stops the boot; **configure this host against memory pressure** — `systemd-oomd` with `ManagedOOMMemoryPressure=kill` on `system.slice`, `ManagedOOMSwap=kill` on the root slice, `ManagedOOMPreference=omit` on docker, containerd, ssh and journald, and an 8G `/swapfile` where the host has no swap at all, through the same helper, so a squeeze kills one workload rather than hanging the machine; a gap there WARNS and the boot goes on (`QITS_HOST_OOM=0` skips it); **make BBR this host's TCP congestion control** — `tcp_bbr` in `/etc/modules-load.d/`, `net.ipv4.tcp_congestion_control=bbr` in `/etc/sysctl.d/90-qits-bbr.conf` and on the running host, so every container created afterwards inherits it; a sysctl file applied after ours setting a different value is named and never edited, and a gap WARNS (`QITS_HOST_BBR=0` skips it); **clone the wrapper repository when this machine has none** — skipped whenever it has one; clone or refresh the 46 platform repositories, plus the three it only READS (`qits-bootstrap-cli`, `qits-landing-app`, `qits-platform-access-cli` — pact consumers and the `qits` binary pin's producer, which the platform neither hosts nor replays: `PlatformModel.READ_ONLY_REPOS`), **and stand each one at this boot's identity** — its newest release tag in a restore, but only where the output CARRIES a version (a deployable or a release publisher); the step-image sources and the SPA seed sources stay on main, as does anything never released; a run setting the ignored `--ship-mains` is warned here; read `.qits-bootstrap.env` |
| 10 | **pack the golden masters every phase 1 build resolves into the `qits-maven-seed` file repository** (`seed-golden-masters`), before anything is built. A `-DskipTests` build resolves TEST scope all the same (so does `-Dmaven.test.skip=true`), the edge — the first image — pins qits-idp's, and the contracts kits phase 12 builds COMPILE against them (`qits-eventstream-contracts` against qits-events'). The pins are every `qits.<app>-golden-masters.version` and every golden-masters coordinate in: every pom of each seed service checkout (read as a reactor, versions resolved — `MavenPins`), each seed library's root pom at every version phase 12 builds, qits-system-runner-daemon at qits-system's pin and qits-runner-javalib at each pinned version (with a pin of the Go runner: qits-runner-javalib as its checkout stands, for its own release in the train). Each is the provider's `golden-masters/` at that release — `git archive` of the tag, or of its `release(<version>):` commit where the tag is gone — packed as `golden-masters/…` in a jar and `deploy-file`d with the packager's pom description. No platform server and no settings: only the deploy plugin comes from Maven Central, into the shared cache. A pin with no source is warned and passed by; the seed image preflight (13–18) is what stops a boot over one a build really needs |
| 11 | **pack the pacts the seed images' provider suites resolve** (`seed-pacts`), the same way: every `eu.wohlben.qits:<consumer repo>-pacts-<provider repo>` the seed service poms pin — fourteen for the edge, ~25 for qits-projects — from the CONSUMER's release at the pinned version (the platform publishes a contract under the publishing repository's `$QITS_VERSION`, its release tag), as the platform's packager lays it out: the `pacts/` directory entry and the top-level `pacts/?*_<provider>.json`, nothing else. Measured 2026-10-30: four pinned pact versions name no tag in their consumer (local or remote) while the `release(<version>):` commit is on main with the pact in it, so the commit stands in. Into the file repository only — no store publish of a pact |
| 12 | seed the qits libraries every build of this platform resolves — `qits-userflows` (test-scoped in seventeen root poms, and `-DskipTests` resolves test scope all the same), `qits-blobstore`, `qits-registries`, `qits-eventstream`, `qits-auth-core`, `qits-containers-driver` — into a run-local file repository, the `qits-maven-seed` volume, with `mvn deploy … file:///repo`. No server fronts it: every seed image build reads it as the named build context `qits-m2`. That is what breaks the first-boot cycle: three of the images below are built out of jars only this platform will ever publish. Every build resolves what it did not build itself — the golden masters of 10 — from that same file repository (`-Dqits.maven.repository.url=file:///repo`, overriding the live-registry default every root pom carries), never from a platform server. Its maven container, every phase-1 maven container below and the ci-daemon build share one download cache — the `qits-maven-cache` volume, mounted at `/cache` and named by `-Dmaven.repo.local` — so Maven Central is read once per machine rather than once per phase. Each of those scripts starts by deleting `eu/wohlben/qits` out of it: third-party bytes are immutable at their version and ours are not, because seed builds reuse calvers across runs. **Each library is deployed at every version the estate still pins, not only at the checkout's** — consumer poms name library versions in root-pom properties and those properties lag, which is harmless on a platform whose store holds every version ever released and fatal on one whose store holds only what this phase puts there (`store-seed`, 51, uploads it all). `PinnedVersions` closes that set out of the checkouts' own tags, oldest version first and the checkout last |
| 13 | **build every `@qits` npm package a seed client pins, from its release, into the `qits-npm-seed` volume** (`seed-npm-packages`, qits-889). The pins are each seed client's committed `package-lock.json` at the webui gitlink its service checkout records — read after `submodule update --init --checkout --force --depth 1` — closed over each jslib's own `pnpm-lock.yaml`: `@qits/ui-components` builds against `@qits/angular` and four providers' golden masters. **A version is built at the release it names**, the tag or its `release(<version>):` commit: a jslib's release run builds the tag and refuses a manifest whose version is not `$QITS_VERSION` (qits-ci `npm-library.yml`), and a golden-masters package is the provider's `golden-masters/` published under the provider's `$QITS_VERSION`. A jslib is `pnpm install --frozen-lockfile && pnpm build` with the pnpm its `packageManager` pins (from npmjs), then `npm pack` of the one `dist/*` carrying a manifest, whose name and version are checked; a golden-masters package is packed in `ContractPackager.npm`'s layout (`package/package.json` — name, version, description, `UNLICENSED`, `files: ["golden-masters/"]` — and `package/golden-masters/…`). In ONE `node:24-bookworm-slim` container, golden masters first and each jslib after what its lock installs; a tarball the volume holds is not rebuilt. **The jslib's own `@qits` pins are retargeted in its scratch copy**: each `resolution: {integrity: …}` of a `@qits` entry in `pnpm-lock.yaml` becomes the local tarball (`tarball: file:.qits-npm/<file>`) with its digest, so the importers — and `--frozen-lockfile` — are untouched; the `.npmrc` is the committed one less its registries and credentials, plus `registry=https://registry.npmjs.org/` and `@qits:registry=http://127.0.0.1:9/` (nothing answers: a scoped package this boot did not build fails rather than resolving from npmjs), and `NpmSeed.refuseServers` stops the phase if a platform host survives. **A pin that cannot be built stops the phase by name** — an unknown `@qits` package, a version with neither tag nor release commit, a release without the tree |
| 14–19 | seed images `qits/platform-edge`, `qits/platform-mirror`, `qits/artifacts`, `qits/githost-goservice`, `qits/oci-postgresql`, `qits/events` — the six that need nothing from a running platform. **Every seed service build resolves the platform's jars from the `qits-maven-seed` volume and third-party ones from Maven Central**: `SeedDockerfile.localMaven` bind-mounts the volume into the build `RUN` (`--mount=type=bind,from=qits-m2,target=/qits-m2`) and replaces the two urls that `RUN` derives from `QITS_DOMAIN` with `file:///qits-m2` and `https://repo.maven.apache.org/maven2`. A service Dockerfile it cannot match, or one that still names `registry.qits.` or `mirror.qits.` in a `RUN` or `ADD` afterwards, stops the phase with the file named — the alternative is a build that silently resolves from the live platform. **`qits/githost-goservice` is a Go build** (qits-githost-goservice, the git host since qits-3155, model `githost-goservice`): `SeedDockerfile.localGo` replaces its `go mod download` `RUN` with one that points every platform module its `go.mod` requires (`qits.<domain>/<repo>[/<dir>] v0.YYYYMMDD.HHMMSS`) at that repository's tree at the matching calver release — copied into `go/<repo>@<release>` of the `qits-maven-seed` volume — with `go mod edit -replace`, and downloads the rest from proxy.golang.org; every later Go build `RUN` gets the volume and the same edit, because `COPY . .` puts the committed `go.mod` back. A directory replacement is not checksummed, so nothing rebuilds a module zip. The seed starts it under the storage its own `deployments.yml` names (databases, the `private:data` volume), and stops the boot if that file deploys it as any application but `qits-githost-goservice` (`PlatformModel.GITHOST`; qits-3156 moves its host to `githost`, not its application). The Java githost, qits-githost-service, is read-only now (`githost-java`): cloned for the golden masters it released, never hosted or deployed. **And before each service build, a preflight**: every `eu.wohlben.qits` coordinate the checkout's poms pin — every scope, `${property}` versions resolved, the reactor's own modules left out (`MavenPins`) — is asked of the volume in ONE throwaway container, and a missing one stops the phase with the whole list, each with its scope and pom, instead of a native build that dies on the first. No build argument and no BuildKit secret is passed. Each build first stands the repository's frontend submodule at its gitlink with `--init --checkout --force --depth 1`: every service declares `update = merge` for that submodule, and on a rerun whose checkout moved to another release tag merging two shallow, unrelated histories is `fatal: refusing to merge unrelated histories` rather than a checkout. **Then a service with a client builds it — the real one, never a placeholder** (qits-889): the webui's committed tree (`git archive HEAD`) goes into a throwaway `node:24-bookworm-slim` container with the `qits-npm-seed` volume; its `package-lock.json` is retargeted there — every `@qits` entry's `resolved` to the phase-12a tarball with that tarball's `integrity`, every `mirror.qits.<domain>/npm/npmjs/` one to the same path on `https://registry.npmjs.org/` (the lock's integrity still holds), anything else naming a platform host stops the build — the `.npmrc` gets phase 12a's treatment, and `npm ci && npm run build` runs, the two lines each service Dockerfile's header asks for. Not npm `overrides`: every `@qits` pin is a direct dependency, which npm refuses to override (EOVERRIDE) unless package.json's own spec changes, and then `npm ci` no longer accepts the lock. The bundle, `dist/<project>/browser`, must hold an `index.html`; it is copied out to `PlatformModel.seedUiPath` and kept in the volume under the webui commit, so a rerun of the same commit unpacks it instead of building. The checkout is never written but for that untracked path. A lock pinning a `@qits` package the volume does not hold stops the phase before the container starts |
| 20 | start postgres and provision every seed service's databases — 21 since qits-889, the workspaces service's pair (its store and its eventstream outbox, `qits_workspaces_goservice` and `qits_workspaces_goservice_eventstream` since qits-3354) among them. **One server since qits-4323**: `<env>-qits-oci-postgresql-private` on qits-private alone (volume `qits-oci-postgresql-private-data`, qits-database-oci's one application, image `qits/qits-oci-postgresql`), hand-started with the generated superuser and handed to the seed stack's service of the same name in `seed-stack`. Every application's databases are on it; the public server `qits-oci-postgresql` and its volume are gone (owner ruling 2026-12-21). Each seed service dials its server through `PG_HOST_<APP>` |
| 21 | **the runner library into the file repository** (`seed-qits-runner`): qits-runner-javalib (qits-runner-protocol, -toolkit, -harness, -toolkit-contracts) from the release tag of the `qits.runner.version` qits-system's runner pins, the whole reactor, with the TEST-scoped dependencies stripped from its module poms in the container's copy — its suites read the retired `qits-ci-runner-protocol`, which nothing can provide. It resolves qits-containers-driver and the golden masters out of the same volume (a settings `<mirror>` of `qits-maven` to `file:///repo`) and the rest from Maven Central direct; the runner's native build (40) reads the jars the same way. Skipped when qits-system pins the Go runner (qits-4812). **No phase from here to 40 talks to a store or a mirror** (qits-889): none runs before the idp, and the store gets all of it from `store-seed` (51) |
| 22–23, 28–29, 31 | gone: they seeded the wire contracts the seed images compiled against. No seed service is a Java build since qits-system and qits-idp are Go (qits-4784, qits-4785) |
| 24–27, 30, 32 | seed images `qits/deployments`, `qits/platform-idp`, `qits/containers`, `qits/projects-goservice`, `qits/system` — four built out of jars the phases above put in the file repository, and `qits/projects-goservice` a Go build like the git host's (qits-3398). It is the projects' owner, in the seed since 2026-08-21 so that a repository has a public address before the first push; `qits/system` is the targets' owner, in the seed since qits-1547 so that a target exists before the first run. The step images follow, `qits/build-images/ci-slot` among them — the one container every run executes in, built at its `ci-slot` stage |
| 33 | **seed image `qits/workspaces`** (qits-889), built like every seed service out of the `qits-maven-seed` volume and preflighted by `MavenPins`. qits-workspaces has no client since qits-1245, and compiles against `qits-workspace-daemon-protocol` at its own pin — which phase 29 seeds for it beside qits-projects' and qits-system's. qits-configuration was built beside it until its retirement (qits-1396); nothing builds, deploys or writes it any more |
| 34–39 | the six step images from qits-build-images-oci |
| 40 | **seed the two toolchain tarballs the musl builder image is built from** — GraalVM's musl toolchain and the zlib source — into the `qits-maven-seed` file repository at the coordinates that image's Dockerfile reads (`eu.wohlben.qits.toolchain`). They stopped being fetched from the internet per build on 2026-09-05, which is right for a platform that has a store and a hole in a bootstrap: nothing in the estate uploads them, so a fresh host's store has neither and the image's `ADD` fails. Each is downloaded from the upstream address that Dockerfile records, checked against the sha256 it records beside it — the pins belong to the repository that consumes the bytes, and this reads them rather than keeping a second copy — and deployed with `deploy:deploy-file` into the file repository, with no settings file: it is the copy the builder build in the row below reads, and `store-seed` (51) carries it into the store. Each gets the pom and the checksums a hand upload leaves, and whatever a registry already holds is skipped. Done with a pin of the Go runner too: the releases of qits-mirror-node-daemon and the Java runner read the two from the store, and nothing else puts them there |
| 41 | the musl builder image `qits/graalvmce-musl-builder:jdk-25`, from the stages `tarballs` and `toolchain` of qits-system-runner-daemon's `docker/Dockerfile`; the runner image is compiled in it. Only those stages and the ARGs above the first one are built, and a file without them stops the phase. It reads the two tarballs above out of the `qits-maven-seed` volume: `SeedDockerfile.localToolchain` turns each `ADD $MUSL_URL`/`ADD $ZLIB_URL` into `COPY --from=qits-m2 /<maven path> <dest>`, so the `*_URL` build-args — whose defaults name `registry.qits.${QITS_DOMAIN}` — go unread and no server is dialled. A Dockerfile whose `ADD` lines it cannot match stops the phase. Skipped when qits-system pins the Go runner |
| 42 | **the target's runner image**, from the release tag qits-system pins (`ARG SYSTEM_RUNNER` in its `internal/config/Dockerfile.pins`). The image name in the pin says which runner it is (qits-4812, `SeedPhases.SYSTEM_RUNNERS`); any other image stops the phase. `qits/qits-system-runner-go` is a Go build of qits-system-runner-godaemon's own Dockerfile, with its platform modules out of the `qits-maven-seed` volume like the Go services'. Either runner says the pinned version in its hello, so it is never told to upgrade to an image a cold registry does not hold. `qits/qits-system-runner` is compiled in the musl builder container and packaged with the `image` stage of the runner's own Dockerfile, its one `COPY --from=build` turned into a copy of the binary this phase built. Tagged under the bare name, under the registry host and under the public `registry.qits.<domain>` name the target is started by. An image the host already holds is not built again. It replaced the `qits/qits-ci-runner` image (qits-1547) |
| — | **the node mirror's image** (`seed-image-mirror-node`, qits-4827), `qits/qits-mirror-node` at the version qits-system pins (`ARG MIRROR_NODE` in the same file), from qits-mirror-node-daemon's release tag: a static musl native build out of the `qits-maven-seed` volume. The host's runner starts it, and no release step runs before it serves |
| 43–47 | **the images the platform starts workspaces and agents from** (qits-889), at the version qits-workspaces pins for `qits/workspace` and qits-projects pins for `qits/project-agent` (the tag of `ARG PROJECT_AGENT_IMAGE` in its `docker/Dockerfile`, qits-3398), each from its repository's RELEASE TAG and producer first: the `qits` binary each workspace base carries (`seed-qits-cli`: from qits-platform-access-monorepo's own Dockerfile. A base that pins `ARG QITS_CLI_IMAGE` gets a Go build, as the file and as the image `qits/qits-platform-access-mcp-service`; a base with the old pom pin gets the Java CLI, a static musl native build); `qits/build-images/node-browser-base` at the tag each base names; `qits/workspace-base` on it, with the binary from that image, or from its context for the old pom pin; then `qits/workspace` (the workspace daemon's native build) and `qits/projects-daemon` + `qits/project-agent` on those bases. **qits-buildkitd cannot see the host's image store**, so every platform-built base is also exported as an OCI layout into the `qits-oci-seed` volume and read back by the next build as a named context (`--oci-layout`, `context:<ref>=oci-layout://…@<digest>`); `SeedDockerfile.localBase` rewrites the base argument's registry default to that reference, and `refusePlatformBases` stops a build any stage of which would still start from `registry.qits.`/`mirror.qits.`. The started images are tagged under `registry.qits.<domain>/qits/<image>:<pin>` too, so this host's target finds them without a pull. The versions that `main` of a repository of the train pins are built too (qits-4828): the base repositories' `main` is ahead of the releases the consumers lead to, and the train builds `main`. For the same reason `seed-image-release-pinned`, right after the seed image of qits-release, builds that image again from each older release tag a Dockerfile pins — `release-tools.Dockerfile` in qits-build-images-oci — and never puts the newest build under an older number Not built: `qits/workspace-editor` (no consumer since qits-1152) and the workspaces runner (retired by the target, qits-1535) — both in `PlatformModel.NOT_BUILT` |
| 48 | resolve the BOOTSTRAP's own idp client (given, kept, generated) and record it in `.qits-bootstrap.env`. One pair, and the run creates every other credential with it |
| 49 | start **qits-platform-idp alone** from the seed stack file. A client cannot be created at a service that is not up, and the idp seeds its first database service client from the pair above — `QITS_IDP_SEED_CLIENT_ID`/`_SECRET`, once per installation, gated by an `idp_seed` marker row rather than by the variables, so every rerun spells them and seeds nothing twice |
| 50 | create the seed services' idp clients against that running idp (`POST /idp/api/service-clients`): qits-projects, qits-deployments, qits-certificates (in the retired edge's place, qits-3273), qits-system (whose targets module commissions every target's credentials with it) and qits-workspaces (whose every peer call carries a bearer, qits-889) — the applications that are up before anything exists that could provision a credential for them. Each secret is recorded in qits-deployments' `pd_resource` registry, keyed by the application and this tier, which is the same row the deployer injects as `QITS_RESOURCE_IDP_*` when it replaces the seed container. Every other application declares an `idp:client` resource and is handed one by the deployer in the ordinary way |
| 51–52 | generate the seed stack file. There is no extras file any more: the deployer reads its settings store, which phase 66 fills. **After the three phases above, because the values are not known until the idp has issued them**: each seed service's block carries `QITS_RESOURCE_IDP_URL`, `_CLIENT_ID` (the wire alias — a client id IS the alias) and `_CLIENT_SECRET`. What the deployer configures itself with is `QITS_PLATFORM_DEPLOYMENTS_*` env on the seed service, and **nothing identity-shaped is in its settings at all**: no `QITS_RESOURCE_IDP_*`, no `QUARKUS_OIDC_CLIENT_*`, no `QITS_IDP_CLIENT*`. For a deployed application the deployer injects the credential from its own registry, and a stored one would shadow the row it keeps current and outlive every rotation of it. **The seed pullers no longer get a bootstrap-written `config.json` on a config volume** (`docker-configs`, retired qits-2266): the deployer and qits-system each write their own under `/tmp/qits-docker` at boot from the `QITS_RESOURCE_IDP_CLIENT_ID`/`_SECRET` pair the seed stack already hands them |
| — | **`seed-tls`** (qits-3273): create the `qits-certificates-seed-tls` volume and give it to uid 1001, so qits-certificates can write the certificate it serves there and the seed registry can read it |
| — | **`registry-tls-handoff`: port 443 is the seed registry's.** A bootstrap ingress in `PUBLIC_TLS` mode is restarted as a port-80-only one (the same progress page, plain HTTP, the mode recorded so a retry keeps it); the seed qits-artifacts publishes 443 from its first start, because every image push goes to `registry.qits.<domain>`. A no-op in the other modes |
| 55–56 | `docker stack deploy` the seed (only what the deployer does not already manage — the rest is left out of the FILE, since a stack deploy takes no service list, and any seed SERVICE of a deployer-managed application is removed); wait for the idp, the edge, the gateway, the store, the mirror, the git host, qits-projects (whose readiness is the two databases it refuses to boot without), ci, the deployer and the bus — all on qits-net. (The container orchestrator was polled here at its own alias until it retired, qits-4264.) |
| 57 | mint the ONE-TIME token the first account registers with (`POST /idp/api/register-tokens`, as the edge's own static client) and record it in `.qits-bootstrap.env`. Once per installation: a rerun that finds `IDP_REGISTER_TOKEN` there mints nothing, because every call makes another key to an admin account. A refusal WARNS and the boot goes on — nothing this platform runs waits on a person registering |
| 58 | **fill the store, once and only here** (`store-seed`, qits-889): ONE container on qits-private, where the seed and the deployed store both answer, uploads the whole `eu/wohlben/qits` subtree of the `qits-maven-seed` volume — the libraries at every pinned version, golden masters, pacts (phase 4's provider replays resolve them), the protocols, the runner, the toolchain tarballs — into `<artifactsUrl>/maven/maven`, a `curl -T` PUT per file presenting the commissioned `bootstrap-publish` bearer on every request. It is the first publish of the boot, so it is where that credential is commissioned: the idp is healthy by now, and there is no bare publish to fall back to — no idp or no secret fails the phase, and with the machine gate off the credential is presented all the same. Each file is asked for with a HEAD first and one the store holds is left alone with its checksums (release paths are immutable, and a rebuilt seed jar's bytes differ); poms go last; `maven-metadata.xml` is not sent, since the store derives it. A second container does the same with the platform's Go modules (qits-4819), into `<artifactsUrl>/go/go`: every version a `go.mod` or `go.sum` on the `main` of a hosted repository names, packed from its release in the checkouts as qits-release packs it. One that has no release here, or does not hash to what `go.sum` holds, is a warning and is not sent; the release that needs it fails later. The store takes modules of one prefix alone, and on another domain than the sources' it is told theirs (`QITS_GO_MODULE_PREFIX`, phase 66). A third container sends the `@qits` npm packages (qits-4824) into `<artifactsUrl>/npm/npm`: every version a `package-lock.json` pins on the `main` of a hosted repository, or in a submodule at the commit `main` records, out of the `qits-npm-seed` volume and built there first when phase 13 did not. Only a tarball with the sha512 that every one of those locks names is sent, as `npm publish` sends it but under the dist-tag `bootstrap`: `latest` is left to the release train. Any other is a warning |
| — | **`dns-records`: the registry's record is in the zone before anything looks the name up.** The Hetzner API with the run's token: `node` A (`QITS_PUBLIC_IP`) and `registry.qits` CNAME `node.<domain>.` are created where missing (label `qits-exposure=public`, TTL 60, qits-dns's shape; nothing existing is changed), then every page of `rrsets?label_selector=qits-exposure=public` is read until both are listed. No DNS lookup, so nothing is negatively cached; bounded by `QITS_EDGE_READY_TIMEOUT`, and a timeout names what is missing |
| — | **`docker-anchor`, then `registry-ready`** (qits-3273): the platform CA from qits-certificates goes to `/etc/docker/certs.d/registry.qits.<domain>/ca.crt` and into this run's trust; then `https://registry.qits.<domain>/v2/` must answer over a certificate that chains to a public root or the platform CA, waited for up to `QITS_EDGE_READY_TIMEOUT`. ACME off or staging is refused at once |
| 59 | **push the six step images, the runner image and the workspace-side images of 44–48 into the store** — the bases too, because phase 4's release builds of the workspace and agent images start `FROM` them through the registry — `docker --config <dir> push registry.qits.<domain>/…` by the host's daemon, through the edge — refused unless `registry-ready` has passed, with the publishing credential as a pair in a 0700 directory of this phase's own. Since 2026-09-22 qits-ci pins a step image by asking the store for its digest and REFUSES a run the store cannot answer for, so an image the host daemon merely holds is an image no run may use. What the store already holds is left alone, which is every rerun and every live platform |
| — | **with `QITS_DOMAIN` only**: nothing is ordered by this run. qits-certificates orders the Let's Encrypt certificate over DNS-01 from its first start in the seed stack and renews it; the bootstrap neither runs certbot nor holds a challenge. A domain boot requires `QITS_ACME_MODE=production`, refused up front otherwise |
| 60 | **push the seed images into the store at their REAL release tag**: each seed-deployed application's `qits/<name>:latest` is tagged `registry.qits.<domain>/qits/<application>:<newest release>` and pushed with the publishing credential, the way phase 52 pushes. The version is the one the deployer reads `deployments.yml` at — a stand-in version would deploy the defaults, with no resources and no host labels. What the store already holds is left alone, and only a 404 counts as "not there": a store that does not answer stops the phase rather than risk a seed build over a released tag |
| 61 | publish each `qits` binary of phase 43 at `daemons/qits-platform-access-cli/<version>` — where a workstation installs from, and where the release build of a workspace base with the old pom pin downloads its own. `images-publish` pushes the CLI's image |
| 62 | hand the bootstrap's publishing credential back to the idp — the last publish of the boot is above it |
| 63 | the `qits` project. The Go qits-projects has no startup self-seed (qits-3398), so this phase creates it through `POST /projects/api/projects` when the listing holds none: name and slug `qits`, a dns record that makes `qits.<domain>` a CNAME of `node.<domain>`. The service creates the project's wrapper repository at the git host in the same call. A rerun finds the project and creates nothing |
| 64 | create the 48 repositories on qits-githost **under a minted UUID** and register each (uuid, name) pair with qits-projects before the next one is touched, recording the pairing in `.qits-bootstrap.env` as it goes. Before the first deployment, because the deployer reads a release's spec name-addressed at its tag and the edge needs the `qits` project to project `<app>.qits.<domain>` at all. The lifecycle PUT is the only thing this run addresses by id — **every push of the boot is `/git/<projectId>/<repo>`** — see [Two coordinates, one seam](#two-coordinates-one-seam) |
| 65 | reconcile the `prod` environment in qits-deployments by PATCH — never delete, which would tear down the platform. Before the first deployment: without a designated platform environment the manual door answers 202 and deploys nothing |
| 66 | **write this installation's settings into the deployer's settings store** (`deployment-settings`, qits-765): one `PUT /deployments/api/settings/{application}/{environment}/{key}` per row of `DeploymentSettings`, under the bootstrap's own `qits:system` bearer. The deployer takes every deployment's environment from those rows and nothing else, so they are written here — after the environment reconcile proves it answers writes, before the first deployment it makes: qits-githost and qits-projects get the push token, the edge its ACME account rows before its own seed deploy — TLS wiring and the ACME on/production defaults are the edge image's own now (qits-2009), so only a row where this installation differs from them is stated: `QITS_EDGE_ACME_ENABLED` only to turn ACME off, `QITS_EDGE_ACME_MODE` only for a mode other than production — qits-ci the daemon override, and qits-release the deployer's address on the private network, `QITS_RELEASE_DEPLOYMENTS_URL`, which answers before and after the deployer's own deployment (qits-4841), and the deployer itself its domain, admin password, registry auth (and `QITS_PORT` plus the registry host names when the port is not 8080), read at its self-update last of the train. On another domain than the sources', the prefix of their Go modules, `qits.<their domain>`, read from every `go.mod` and `go.sum` on the `main` of the hosted repositories (qits-4823): `QITS_GO_MODULE_PREFIX` for qits-artifacts, qits-release and qits-system, `QITS_MAINTENANCE_INTERNAL_GO_PREFIXES` for qits-maintenance; the seed stack gives its two the same. Files that disagree, or none, stop the boot in `sources`. On the sources' own domain no such row is written: the services derive the value. A PUT is an upsert, so a rerun writes the same rows again; no value is printed |
| — | **`certificate-ready`** (qits-4836): wait until qits-certificates holds the Let's Encrypt certificate for `<domain>`, `*.<domain>` and `*.qits.<domain>`, for up to `QITS_EDGE_READY_TIMEOUT`. The first deployment is next, and the deployer hands every service the certificate held then. At most two new orders, each by a restart of the service; a failure shows what the service said |
| — | **write the private names the first deployments ask for** (`seed-names`, qits-4838), each with the address of the seed service that answers now, and wait until the zone's name servers answer them. The seed deploys below correct them one by one. See "The private names before qits-dns" |
| 67–78 (*) | **step two: the seed images, put live by the deployer before anything is built** — qits-idp, **qits-certificates** (qits-2524, qits-2645: the platform's own certificate authority, directly after the idp whose client it holds — see `PlatformModel.SEED_DEPLOYED`), qits-projects, qits-workspaces, qits-events, qits-platform-mirror, qits-artifacts, qits-githost, qits-ci, qits-system, **qits-network-access** (qits-2830: directly before the edge, so its image is pulled while the seed edge still serves the registry publicly and it is running when the edge's deployment brings the private edge up — it reads `PrivateEdgeAnnounced`, and its join door answers 409 until it has; like qits-certificates it has no block in the seed stack, and the deployer creates it fresh with its two databases on the private postgres and its idp client), **qits-onboarding** (qits-4784: qits-system asks it for the token of every target's install line, so it runs before `target-localhost`; no block in the seed stack either), **qits-gateway** (qits-3284: after qits-network-access and before the edge; it starts in standby while the edge holds the tunnel and takes it over only by its own cutover spec; a seed-deploy-only service with no release tag is passed by, image and deploy both), qits-platform-edge, in the train's order. **qits-dns** (qits-3256, D6) is seeded directly after qits-events, because both edge resolvers forward to it from their first deployment; it has no block in the seed stack either. qits-public is not seeded: the train deploys it. Each pushes `main` and its newest release tag quietly, then hands the deployer that version at its manual door, `POST /deployments/api/events/software-released` (`qits:system`, which the bootstrap's own idp client holds), and waits for the row. **It is recorded as `SEED_DEPLOYED_<APP>=<version>` in `.qits-bootstrap.env` BEFORE the door is posted**: from then on the deployer holds a request for that version, so the release run's own `SoftwareRelease` of it is not newer and deploys nothing — the train has to know to hand it over again. An application already live at that version is neither deployed nor recorded. The deployer itself is not among them: its self-update stays last of the train,. **The edge's phase retires the bootstrap ingress**, after its source is on the git host and before its service is created. (*) qits-certificates and qits-network-access added one phase each here, and `seed-image-network-access` one in step one; every phase number below this row in this walkthrough predates them and is not renumbered |
| 78 | **the platform's edge serves what the target is about to dial**: `https://system.qits.<domain>/system/api/targets/install.sh`, `https://idp.qits.<domain>/idp/token`, `https://registry.qits.<domain>/v2/` and `https://projects.qits.<domain>/projects/q/health/ready` — the names the target's runner dials — each answering with its own status over a certificate the JVM trusts; a failed handshake, a 5xx, a 404 or a 421 keeps it waiting, for at most `QITS_EDGE_READY_TIMEOUT`. All four are private hosts, so the phase first waits, from the same budget, for the resolver edge's VIP on `qits-private` and then asks them from one short-lived helper per poll on `qits-private`, created with `--dns <vip> --dns <upstream>…` in the payload image (qits-2811); no resolver edge fails the phase naming the miss. No domain, or `QITS_ACME_MODE` staging or off, can never pass, so each is refused before the boot starts, and again here. It probed qits-ci's runner install script until that door went (qits-1547), and qits-ci's readiness until qits-ci left the seed (qits-4058). **A pass is the run's names-ready signal**: it latches the names it proved, and a PUBLIC application's would move off its alias for good — all four are private, so this run stays on their aliases over `qits-private` — see [Running it](#running-it) |
| 79 | **declare this host's target** (`target-localhost`) — but only when qits-system lists NO target, or when its `localhost` target carries the id this installation recorded (`LOCALHOST_TARGET_ID` in `.qits-bootstrap.env`). A lone `localhost` that never registered and was never seen is the crash window between the create and the record, and counts as ours. **Any other listing is a skip, and phase 70 skips with it**: the live estate's targets are machines a person installed, and a re-bootstrap there starts nothing. For a target of ours: declare it (`POST /system/api/targets`, `{name: localhost, description, reservations{workspace: 1, desk: 1}}`) and record its id at once. Then offer release memory on it (`PATCH`, `{releaseMemory: <MB>}`, qits-4827), which the create cannot set and without which no release finds a node: half of the machine's memory and at least 10240 MB, the train's largest step (`TargetSlots.releaseMemoryFor`). The same call turns the node's git and artifacts mirrors on. A rerun offers it only on a target that never registered and offers none, so a person's setting stays. A runner image neither on this host nor in the store stops the phase here, before anything is declared; pulling one the store holds waits for `target-runner` |
| 80 | **join this host to the private network as that target's node** (`host-join`, qits-2830) — README "Joining by hand" of qits-network-access-service, automated. A temporary `alpine/socat` on `qits-private` publishes `127.0.0.1:18090` → `<env>-qits-network-access:8080`; a privileged `alpine:3` with the host's network fetches `GET /network-access/api/nodes/qits-node-tunnel` through it with the bootstrap's own `qits:system` bearer and installs it at `/usr/local/bin/qits-node-tunnel` (0755); `qits-node-tunnel join --url http://127.0.0.1:18090/network-access --target <id> --name <the host's short name>` runs in the host's mount and network namespaces (`nsenter -t 1 -m -n`); the target is recorded in `/etc/qits/node-tunnel/bootstrap-target`; the forward is removed in a `finally`. The bearer is the environment NAME `QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN` on both command lines, its value only in the docker client's environment, masked. A refusal — 409 while no tunnel holder (qits-gateway) has reported itself, no `/dev/net/tun`, no systemd — fails the phase with the helper's own words. Then, bounded by `QITS_EDGE_READY_TIMEOUT`, it waits until `systemctl is-active qits-node-tunnel` and a TCP connect from the host's namespace to the tunnel's resolver, `100.96.0.1:53`, both succeed, and proves the purpose: `docker run --dns 100.96.0.1 curlimages/curl https://registry.qits.<domain>/v2/` answers 401, or the phase fails. Neither dials the private edge (qits-3284). **A rerun on a joined host joins nothing**: with the unit active and the record naming this target there is no forward and no join, only the wait and the proof. A host joined by hand has no record and is joined once more; the helper keeps its key, so the door answers the same peer |
| 81 | **start this host's target runner** (`target-runner`): pull the runner image by its registry name when this host does not hold it — a host pull of the private registry, through the tunnel phase 80 proved; make sure `qits_shared_dot_claude`, `qits_shared_m2` and `qits_shared_pnpm` exist; then start the container labelled with that id if one exists (one created and never started is removed first), or create it with the install line's container contract — `--restart unless-stopped`, the two `qits.system.runner.*` labels, the socket, `qits-system-runner-state-<id8>:/var/lib/qits-system-runner`, `QITS_SYSTEM_RUNNER_ID`, `_SLOTS` (`TargetSlots`: `max(2, floor((total GiB - 10) / 4))`), `_URL` (what the answer's install line names), the registration token by NAME, then `_CREDENTIAL_VOLUME`, `_M2_VOLUME` and `_PNPM_VOLUME` naming the three shared volumes, plus one `--dns` per resolver: the resolver edge's VIP, then the upstreams. No `--network` — the default bridge — then `docker network connect qits-private <id>`, then `docker start <id>`, qits-2775's successor shape; the resolver edge is awaited before anything is declared, and without one the phase fails naming the miss. A registered target is started with no token, on the client its state volume holds. Refused with `QITS_MACHINE_AUTH=0`: the runner's socket reads its subject off a validated bearer |
| 82 | wait for qits-system to report that target **connected**, then greenlight it: a new target is quarantined awaiting its first health check, and the bootstrap does not wait on it — the first release request is the proof the check would have been. The greenlight goes with the bootstrap's own bearer (`qits:system`, which the door admits since qits-1333 — no forwarded identity pair); a target already in service is not greenlit again. It waits for **connected and greenlit only, never for a sign-in**: a failing `login` or `slots` check is reported and never quarantines a target, and CI leases are not gated by sign-in, so the release requests run on a host nobody has signed in on. Its WORKSPACE and DESK leases do wait: they stay QUEUED, saying why, until someone runs `qits targets sign-in --target localhost` and the printed command on this host — or the shared `qits_shared_dot_claude` volume already carries a login, which is the usual case on a host the platform ran on before. A target that never connects fails with qits-system's view of it and the container's last twenty log lines |
| — | wait until this host's **node mirror serves git and artifacts** (`target-mirrors`, qits-4827): one health check per poll, until the runner's `nodeMirror` check says that both are routed to the mirror, for at most `QITS_EDGE_READY_TIMEOUT`. No command of a release starts on the node before that. A timeout names what the check last said. When this target offers no release memory it is a skip if another target does, and otherwise a stop with the command that sets it |
| 81–82 | **step four: the first build.** Push the seeded repositories to the git host; pre-seed the seeded histories with an ordinary push. The seeded push is here because every deployable's gitlinks have to be advertised before ci clones it |
| 83–93 | **one qits-release request per publisher the platform pins** (`release-<repository>`, qits-4061), libraries and images before the deployables that consume them. Per repository: push `main`; push a branch `bootstrap/<main sha>` holding ONE commit on main that adds `BOOTSTRAP.md` and nothing else (written with a temporary index, with main's own date, so a rerun writes the same commit); for a consumer, wait (`QITS_MAINTENANCE_TIMEOUT`) until qits-maintenance lists, for each pin of a producer released earlier in this train, a `latest` at least that version; then `POST /release/api/repositories/{repoId}/release-requests` with `{"branch":"bootstrap/<sha>"}` and wait (`QITS_RELEASE_TIMEOUT`) for `FINALIZED`. A `409 NO_SHORT_SLUG` is asked again for up to ten minutes. The consumer's owed pin bump is not the bootstrap's: qits-maintenance joins it to the open request (qits-4064). Older pinned versions are not rebuilt any more |
| 94–110 | **the same, one request per deployable** (`deploy-<application>`), in `CutoverRules` order: a deployable's request also deploys it, so `FINALIZED` means it runs at the released version. The postgres server is no deploy (`BootOrder.SEED_HELD_RESOURCES`). The seed-deployed applications are deployed AGAIN here, from the release's own image; their `SEED_DEPLOYED_<APP>` record goes when the request is `FINALIZED` |
| — | **qits-maintenance opens bump requests by itself again** (`bumps-on`, qits-4838). `deployment-settings` gave it quiet hours for the whole day (`QITS_MAINTENANCE_BUMP_DISPATCH_QUIET_HOURS`), so no bump request of its own took the train's release memory; it still joined owed bumps to the train's open requests. This phase opens the setting, deploys the version that runs once more so that it is read, and then removes the row. A run that stops before it leaves the row, and the next run ends it. Quiet hours a person set are left alone, and a platform that already runs qits-maintenance is not given any |
| — | **qits-orchestrator cleans up by itself again** (`cleanup-on`, qits-4849). `deployment-settings` switched its clean-up off (`QITS_ORCHESTRATOR_GC_ENABLED`), the nightly one and the one 10 to 30 minutes after a deployment: it could have deleted, from the store, a version that a repository still to be released builds from. It works as `bumps-on` does, and a run that stops before it leaves the clean-up off for the next run to end. A person's own `true` or `false` is left alone |
| 111 | the closing report — it names the target's runner container this run started or found |
| 112 | **reclaim the bootstrap's build plane, minus the part the platform now owns.** `docker buildx rm` for every `qits-bootstrap-builder*` a host still carries from the buildx era — the container and its state volume, 13.7 GB measured on wohlben.eu — then `qits-maven-seed` and the `qits-maven-cache` download cache when nothing holds them. **`qits-buildkitd` and `qits-buildkitd-state` are LEFT STANDING**, so a rerun's seed builds find the warm cache (the retired container orchestrator used to re-ensure that container; nothing does now). Last because nothing above it may build after it, and because the phase above only BUILDS the closing account — it is printed once every phase has run. `QITS_KEEP_BUILDER=1` skips it: a re-bootstrap without the warm seed caches re-fetches Maven Central, which is the dev loop's price and not a server's. It removes no IMAGES — a dangling image carries no record of the tag it held, so nothing here can tell one of ours from one of somebody else's; attributed image deletion is each target's own host cleanup, driven by qits-orchestrator through qits-system with the pin set in hand (epic qits-3745) |

**A request that needs a person stops the boot, in the request's own words** (qits-4061):
`REJECTED`, `CONFLICTED`, `SOURCE_MISSING`, `WITHDRAWN`, `OBSOLETE` and `FAILED`, a `RELEASED`
request whose deploy failed or is held, and a request that waits for an approval, naming each
requirement not yet met. A `FAILED` release that qits-release tries again by itself is waited for,
within `QITS_RELEASE_TIMEOUT` for all of its tries. The message prints commands for this server that
need neither the web app nor the `qits` CLI (qits-4849): they show the request, its steps and the
failed step's log, and act on it where the bootstrap's own client may.

**A rerun finds the request again by its branch.** A `FINALIZED` one is passed by, an open one is
joined (placement `PRESENT`), and one that has its version is taken up without opening it again. One
that had already failed is **rerun once** (qits-4849) and then waited for: a `REJECTED` one from its
build (`QA`), a `FAILED` one from its publish (`PUBLISH`), and one whose deploy failed from there
(`DEPLOY`, after the version is handed to the deployer again). When it fails again, the run stops. A
request that fails during a run stops it at once, and starting again reruns it. Conflicts, missing
sources, declined or missing approvals and held deploys need a person. A `main` the git host has moved past — qits-release merged the last
request — is not pushed over.

While a deploy phase waits it also talks: each poll prints the request's state and queue reason,
and the deployer's account of the application — registered, deployed, failed — is relayed from its
container log under `pd|`. Silence during a wait is therefore always the platform being silent,
never the display.

Phase 19 asks first whether qits-artifacts is already serving — by GET on the artifacts API's own
health at the store's wire alias. On a platform whose store is deployed, the answer is yes: that
container reads the same database and answers the same API, so the phase waits for it instead of
starting a seed beside it.

### The build plane: qits-buildkitd

**Every image this run builds goes to one BuildKit container.** The
first build of a run ensures `qits-buildkitd` — `moby/buildkit:v0.33.0`, `--privileged`,
`--restart unless-stopped`, `--oom-score-adj 500`, the 9 GB / 4 cpu bounds the old buildx
driver-opts carried, and the named volume `qits-buildkitd-state` at `/var/lib/buildkit` — and then
leaves it standing at the end, so a rerun's seed builds find the warm cache. The container
orchestrator used to re-ensure the same name, image and state volume onto `qits-net` for the CI
builds that dialled `tcp://qits-buildkitd:1234`; it is retired (epic qits-3745), every release
build now runs on a target's own buildkitd, and nothing re-ensures this container any more.

It runs on the **host network** while the bootstrap owns it: the client reaches the daemon on the
host's loopback, and a build's `RUN` reaches the internet — upstream base layers, Maven Central,
nodejs.org — through the host's own network. Nothing of this platform is reached over the network
by a seed build. It binds `tcp://0.0.0.0:1234` rather than the loopback, which kept
the same container usable when the orchestrator moved it onto `qits-net`.

**The host has no `buildctl`, so the client is the same image with its entrypoint replaced:**

    docker run --rm --network host \
      -v <context>:/ctx:ro -v <dockerfiles>:/dfdir:ro -v <out>:/out \
      -v qits-maven-seed:/named/qits-m2:ro \
      --entrypoint buildctl moby/buildkit:v0.33.0 --addr tcp://127.0.0.1:1234 \
      build --frontend dockerfile.v0 --local context=/ctx --local dockerfile=/dfdir \
      --opt filename=Dockerfile \
      --local qits-m2=/named/qits-m2 --opt context:qits-m2=local:qits-m2 \
      --output type=docker,name=<tag>,dest=/out/image.tar

followed by `docker load -i <out>/image.tar`. That pair is what replaces buildx's `--load`: the
image lands in the host daemon's store under the same tag it always did, so the `docker tag` after a
step image, the `docker create` of the ci-daemon build and `stack deploy --resolve-image never` know
nothing about any of it.

Three consequences are worth stating, because each of them is a thing that used to work by accident:

- **There is no `-f -`.** The seed builds rewrite the Dockerfile in memory (the mirror-prefix
  rewrite) and buildctl reads a named file out of a local mount, so the text is written to a scratch
  directory instead of fed on stdin. The checkout is still untouched, which was the whole point.
- **The scratch directories live under `QITS_SRC`, not under `/tmp`.** The buildctl client is a
  CONTAINER, so its `-v` paths are resolved by the host daemon — the one place in the Docker facade
  where a path is not the client's. A temp directory in the payload container's own `/tmp` names
  nothing the host has heard of. `QITS_SRC` is bind-mounted at its own path by the launcher, so it
  means the same directory on both sides.
- **A named context is a VOLUME.** The `qits-maven-seed` volume is mounted read-only into the client
  and named to the frontend, so a seed Dockerfile reads it as `--mount=type=bind,from=qits-m2` or
  `COPY --from=qits-m2`. A volume is resolved by the daemon like every other `-v` of that container,
  so there is no path to get wrong. The seed service and musl builder builds get it; the step images
  resolve nothing of the platform and get none.
- **No build carries a secret.** The service Dockerfiles' `--mount=type=secret,id=qits-client-*`
  lines stay as they are; with no secret passed they mount nothing, and each Dockerfile's `|| true`
  reads that as an empty credential the file repository never asks for.

The teardown phase sweeps whatever `qits-bootstrap-builder*` buildx builders a host still carries
from before this — nothing creates one any more — and leaves `qits-buildkitd` and its cache alone.

## Two coordinates, one seam

A repository on this platform has **two** identifiers and only one of them is public.

- The **storage id** is qits-githost's key, and it is a minted **UUID** — opaque, with nothing in it
  that anyone above the seam says. `/git/<storage id>` is the address of the store, and the deployed
  git host serves that scheme to qits-projects' own service client and to nobody else —
  `qits.githost.storage-client` names the client and the guard demands its self-role
  (`clients/<id>`, which qits-idp stamps into that client's bearers and no other's). A caller
  holding a storage url is a defect, not a shortcut.
- The **public identity** is `(projectId, repoName)`. `/git/<projectId>/<repo>.git` is the one clone
  and push url there is — for CI, the daemons, a deploy push and a person alike — and the git
  host's own repository registry is its only authority (epic qits-3368; it used to be qits-projects'
  alias table, copied to the git host). A clone url serves once the repository is adopted into that
  registry. The first segment may be the project's
  **slug**, which is the public spelling the closing report prints
  (`/git/qits/qits-ci-service.git`); the id is matched first and always works, so machine paths keep
  using it.

**This program creates the bares, so it mints the ids — and it registers each pair before it pushes
to it.** The git host's registry answers from the seed on, and qits-projects is a seed service, so
the `qits` project exists minutes before the first push rather than fourteen deploy phases later. Three consequences, and each is a phase boundary:

1. **`qits-project` comes before the first bare.** It finds the `qits` project in qits-projects, or
   creates it there when there is none (qits-3398: the Go service has no startup self-seed).
2. **`git-repos` does three acts per repository and does them in one order.** Mint the UUID, `PUT
   /git/<uuid>`, then register the pair through
   `POST /githost/api/projects/{projectId}/repositories/adopt` with `{repositoryId, name}` — which
   is idempotent on the storage id, so a rerun costs one request per repository. It sends no backup
   url: the git host refuses an absolute one while it holds no wrapper row with a backup url
   (`400 backup-url-refused`), which is a fresh seed, and its wrapper reconcile derives the target
   from `../<name>.git` later. Before creating, a name is resolved by the project's slug at
   `GET /githost/api/projects/{projectSlug}/repositories/{name}`; one that resolves is not created
   again. The pairing is written to `.qits-bootstrap.env`
   *before* the bare is made and read back by `recorded-state`: a UUID has nothing to re-derive it
   from, so a run that lost it would address bares it never created.
3. **Every push of the run is name-addressed.** The lifecycle PUT is the only thing this program
   ever addresses by id. Name-addressed pushes are what put `projectId` and `repoName` on the push's
   event, which is what gives every later build a `QITS_CI_PROJECT_ID` and a sibling submodule url
   that resolves — and what lets qits-ci's trigger selection match the release replays by name.

**The guard is staged, and the staging is the placement of one key.** The seed git host does not
carry `qits.githost.storage-client` at all — it cannot, because this program creates every
repository on it over the storage scheme, and the credential those PUTs present is the BOOTSTRAP's
while the guard demands one other client's self-role. Seeding qits-projects did not change that and
could not. The key is the deployed git host's own default, so the platform this run leaves behind
is guarded and the run itself is not locked out of its own first phase. A rerun meets the guard at
`git-repos` and asks qits-projects what each name resolves to before it asks the store for anything.

**The seed qits-projects is the Go service** (qits-3398). It has no startup self-seed and no
wrapper reconcile, so the switches that held the Java service's back for the seed window
(`QITS_STARTUP_SEED_ENABLED`, `QITS_STARTUP_SEED_RECONCILE_REPOSITORIES`) are gone with it. It owns
the desks and the dispatch, and its events carry no name prefix: the seed stack and the deployment
settings both say so (`QITS_PROJECTS_DESKS_OWNED`, `QITS_PROJECTS_DISPATCH_OWNED`,
`QITS_EVENTSTREAM_NAME_PREFIX`).

## Two planes, no branch

`main` is the integration trunk of every repository and deploys nothing. **Nothing that is pushed
deploys.** What deploys is a RELEASE: qits-projects tags it, the repository's own release recipe
builds that tag and publishes `qits/<app>:<version>`, qits-release announces one `SoftwareRelease` per
published artifact, and qits-deployments turns the docker one into a deployment request and pulls
that image. `environment/<name>` and `platform/main` are both retired, and the deployer's
environments have no branch column to hold either.

A bootstrap therefore deploys a VERSION rather than a ref: per repository it pushes main and opens
an ordinary qits-release request for a `bootstrap/<main sha>` branch on it (qits-4061), and the
deployer takes the version that request releases. `--ship-mains` is ignored: main reaches the
platform only through a release.

**The seed is built from that same commit**, and it has to be. A seed container is scaffolding, but
it is scaffolding that touches the platform's data: a seed qits-ci built from main applies main's
Flyway migrations, and the released successor the train deploys minutes later refuses to start
against a schema ahead of it — `Detected applied migration not resolved locally`, measured on the
first restore-default boot, where it crash-looped until it was unpicked by hand. So the `sources`
phase stands the checkout at its release tag and every later phase reads that tree: one commit per
repository per boot, seed and successor alike.

**Only where the output carries a version, though**, and that scope is the other half of the rule. A
deployable and a release publisher each have a last release the platform can state and consumers
pin. Everything else that gets seeded — qits-build-images-oci's step images, the SPA checkouts (a
seed client is built from its service's webui gitlink, not from them) — is rebuilt from source every
boot and pinned by nobody, so its tags go stale without anyone noticing. Measured the next run:
qits-build-images-oci's newest tag was three days behind main and predated the passwd-backed `build`
user its step images grew when steps stopped running as root, so the seed maven-base built from it
could not launch a step declaring `user: build` — "unable to find user build: no matching entries in
passwd file". Those repositories stay on main in both modes.

| plane | applications | wire alias | container |
| --- | --- | --- | --- |
| environment | projects, observability, workspaces, stt, artifacts, githost, containers, oci-postgresql-private | `<env>-qits-<app>` | `qits-pd-<env>-qits-<app>-<id8>` |
| platform | platform-edge, platform-idp, platform-mirror, deployments, events, platform-orchestrator, platform-maintenance, platform-system | `qits-<app>` | `qits-pd-qits-<app>-<id8>` |

**qits-deployments and qits-events moved to the platform plane on 2026-08-17**, and their aliases
stayed bare — `qits-deployments`, `qits-events` — rather than becoming `qits-platform-*` ones. The
REPOSITORIES say the plane instead (`qits-deployments-platform-service`,
`qits-events-platform-service`): a rename moves the repository and nothing the running platform
answers to. The deployer moved because an environment is becoming a cross-environment entity — one
tier gating another — which cannot live inside one tier's deployer;
the bus moved because which broker a service dials WAS the scope, so a platform deployer on a
per-tier bus could announce to one tier only.

**qits-platform-orchestrator joined the plane on 2026-08-21.** It runs the platform's technical
processes — multi-step jobs that only send requests to peers, the first being the unified
deletion run — and what such a run reclaims is one MACHINE's image store, volumes and build
cache, however many tiers share it. Two per-tier copies would be two schedulers pruning the same
docker daemon on their own clocks, each blind to what the other pinned. It mints a bearer per
peer (qits-artifacts, qits-containers, qits-ci, the deployer) from one idp client, built over the
one platform audience every peer accepts.

**qits-platform-maintenance joined the plane on 2026-08-22.** It holds the dependency inventory of
every repository in the catalog — what each manifest pins, what the latest version is, which
upgrades are pending — and asks qits-ci to apply them on a maintenance branch. What it inventories
is one catalog's, so a per-tier copy would scan the same repositories twice and push the same
branch on two clocks; which CI applies a bump IS a tier's, and that is one configured address
(`QITS_MAINTENANCE_TARGETS_CI_URL`) rather than a second instance. It holds a named idp client per
GUARDED peer — qits-projects, qits-githost, qits-ci — and the wildcard `project=*` claim, because
ci's trigger route demands every project even for a bump that names one repository. The registries
it reads versions from are unguarded on `qits-net`, so it holds no client for them. It is **not** a
seed service: nothing calls it, so nothing waits on it.

**qits-platform-system joined the plane on 2026-08-23, and it is the THIRD holder of the host's
docker socket** — after qits-containers and the deployer. It is the base system panels: the host,
the swarm, this node's containers, a live `glances` terminal and a shell into any container, so
operators stop falling back to ssh. What it shows is a MACHINE, which has no per-tier half, and two
copies would be two boot sweeps deleting each other's terminal containers. The socket is granted by the
bind its own `deployments.yml` declares, deliberately and on the record: the alternative was an exec endpoint on
qits-containers' machine API, which would put a shell into any container behind a credential every
service on `qits-net` can mint. It stays behind `qits:admin` in one admin console instead, and a
console that owns the PTYs has to hold the socket itself. Its idp client is a DOCKER CREDENTIAL
first — the glances image is pulled through the platform mirror, so its `config.json` is the one the
bootstrap writes with two hosts rather than one, and since the targets module it is also the client
every target's credentials are commissioned with. **It is a seed service since qits-1547**, with its
own two databases (the targets store and its eventstream outbox): every CI run is a lease on one of
its targets, and the first run of a bootstrap is minutes after the seed comes up.

**This host's target holds the socket too, and it is a container, not a deployment.** Every CI run
is a lease on a qits-system target since qits-1547, so a run is a connected target's or nobody's —
this host's included. Every target elsewhere is a machine a person installs with the install line
from the System UI's Targets page; on a cold platform there is no person, so phases 69–70 start the
first one — after the platform is up as it runs in steady state and before the first build — and it
stays as the platform's own target: the normal runner image, Java or Go, at the version
qits-system pins, as a plain `docker run` with the install line's own container contract, declared
to qits-system as `localhost`, and registering at the address the create's install line names with a
registration token like any other. It reaches `https://system.qits.<domain>`, `idp.qits.<domain>` and
`registry.qits.<domain>` through the platform's own edge, which phase 68 proved serves them over a
trusted certificate.

It is **not deployer-managed, and there is deliberately no settings row or deployment spec for it**: the runner rolls
itself over when qits-system pins a newer version, by starting a successor container and leaving,
and a deployer replacing the same container would be two actors racing to remove it. So it is in no
stack file and no deployments.yml, the seed's cutovers pass it by, and the deployed qits-system —
the same database at the same alias — is simply redialled.

**The runner is not released by the train, Java or Go.** The registry holds the pinned image because
`images-publish` pushed it, and qits-system pins it in a file the train's order does not read. The
first release of the runner's repository on the new platform publishes the next image; then
qits-maintenance bumps the pin, qits-system is released, and it tells every runner to upgrade.

**What only a real bootstrap proves** (qits-4812): that buildkit builds the Go runner's image out of
the volume, that the registry takes the push, and that the started runner registers, connects and
executes the first release request.

**Whose target it is decides everything.** The phase acts only when qits-system lists no target or
when the `localhost` target carries the id this installation recorded in `.qits-bootstrap.env`, and
the one other target it adopts is a lone `localhost` that never registered and was never seen — the
crash window between the create and the record. Anything else is somebody's, and a rerun over it
starts nothing. **A registered target whose container and state volume are both gone** is one whose
credential is lost for good: the phase stops and names it, and the repair is a person's.

It replaced this host's CI runner (`qits/qits-ci-runner`, qits-1547) and its workspaces runner
(qits-1535); a host that ran either keeps their containers until a person removes them (the epic's
person steps).

A **platform** service is one instance for the whole platform, joined to every environment's
networks, belonging to no tier — so it appears in no per-environment deployment listing, and the
CLI watches docker for it instead: a container under the prefix above running the image tagged with
the sha it pushed. An environment service is watched through its deployment row.

The **wire alias** is the address peers dial and the name a cutover finds its predecessor by. The
seed SERVICES are named after it — a stack ignores `container_name`, and a service resolves under
`qits_<alias>` and under the bare alias both — which is what makes the generated stack file's own
addresses right from the first second rather than from the first cutover.

**qits-platform-edge binds the host's only HTTP port** and dispatches each request from its
projected deployment endpoints. The three byte-plane names route straight to their services,
because a docker client and a git client own their own roots (`/v2`, `/git`) and cannot be given a
path prefix. An authoritative route miss is a 404; a projection that has not caught up is a 503.

**qits-deployments owns both halves**: the topology (environments, services, links) and the
execution (deployment rows, the health-gated cutover, the rollback pins). It is the merge-back of
qits-cd and qits-serviceregistry, and both are superseded — the bootstrap still creates their
repositories and pushes their histories, and deploys neither.

## How it differs from the shell port

`qits-local-up.sh` was a POSIX shell script run as a throwaway `docker:cli` container with the
docker socket and the wrapper mounted. It is in the wrapper repository's git history.

Same phases, same order, same idempotence, and the same network position: this CLI is a container
on `qits-net` too, so it reaches the platform at the same wire aliases the script did. One
deliberate difference is left, and it is the one the socket coming back did not undo:

- **No `/out` mount and no worktree gitdir contortions.** The wrapper's checkouts are read where
  they are, and the stack file and `.qits-bootstrap.env` are written back beside them. That holds
  because nearly every path this program puts on a docker command line is read by the CLIENT —
  `docker cp` reads the source here, and `docker stack deploy -c` is parsed here. The image builds
  are the one exception, and they pay for it: they go through a buildctl CONTAINER, whose `-v`
  paths the host daemon resolves, so their scratch directories sit under `QITS_SRC` — a path the
  launcher mounts at its own name.

Two things about the addressing are worth stating plainly:

- **ci and the deployer are dialled at the EDGE**, `<env>-qits-platform-edge:8080`, not at their own
  aliases — the edge and the gateway's route table are the path every other client takes, and a
  bootstrap that stopped exercising it would stop noticing when it breaks. Calls made while the
  edge, the gateway or artifacts is mid-cutover are expected and retried rather than fatal.
- **qits-platform-idp publishes no host port on purpose** and sits on no gateway route:
  `/idp/token` behind an unauthenticated gateway is a token vending machine. It used to be reached
  by a throwaway `curlimages/curl` container per call, borrowing the network position this CLI now
  holds. The platform's exposure is unchanged, which is the property worth keeping.

Five additions:

- **The container is the program's own doing.** The script was started as a `docker:cli` container
  by the shim around it; this binary is started on the host and puts itself inside an image it
  builds. Nothing outside has to know the mounts, the socket group or the marker, so there is one
  place where the run's shape is decided and it is under test.
- A platform service is only counted live when its container is not `unhealthy`. The shell port's
  docker-based check once counted a `running/unhealthy` idp as live, and the rollback that followed
  looked like a success.
- **A source that cannot be trusted stops the boot.** The script, and this CLI until 2026-08-08,
  answered a wrapper path that was not a checkout by cloning from GitHub instead, and a refresh
  that would not fast-forward by building what was already on disk. Both produced a working-looking
  run of the wrong commit. Now: an ABSENT directory still falls back to the org URL — not every
  repository in the model has to be a submodule of this wrapper — and so does an EMPTY one, which
  is what git leaves at a gitlink whose submodule was never checked out. A directory that holds
  something and is not a checkout, or a refresh that fails, ends the run and names the fix.
- **The platform host joins its own private network** (qits-2830). The script never had to: the
  byte plane was public then. Since the registry and the mirror moved behind the private edge,
  every host pull after the registry's seed deploy needs a `qits0` node tunnel, and a target this
  program declares never runs the install line that would join it. So qits-network-access and
  qits-gateway are seed-deployed, and `host-join` — right after `target-localhost` — does what that
  install line's `join_network` does on every other node, through a temporary forward.
  `seed-deploy-artifacts-goservice` follows, and `registry-tunnel` waits until the registry answers through
  the tunnel.
- **A machine with nothing on it is enough.** The script had to be run from a wrapper checkout,
  and so did this CLI until now: no checkout was "no wrapper directory at …" and a stopped boot.
  A cold machine cannot have one — the git host that would serve it is what the bootstrap creates —
  so the `wrapper` phase clones qits-qits from the org into the working directory and the run
  carries on with it. Without its submodules, on purpose: `sources` clones each repository from the
  org anyway. A cold start ends with a platform and with a checkout to rerun from.

## Trial: a cold boot on a spare machine

For a first run on a rented server with a spare domain. No bare machine has finished one yet.
**Never use the server or the domain of a live platform**: a bootstrap replaces the data of the one
and writes into the zone of the other.

**1. The server.**

- amd64 Linux with glibc and systemd: Debian or Ubuntu. Nothing else runs on it.
- 8 CPUs; fewer than 4 are refused. 32 GB of memory; under 15 GiB is refused.
- About 200 GB of free disk. This is an estimate, not a measurement; less only gives a warning.
- `/dev/net/tun`. Virtual machines have it. An LXC container needs it passed through.
- `/dev/kvm` only to release the Android app afterwards: that release runs an emulator. A virtual
  machine has it with nested virtualisation. The bootstrap itself does not need it.
- A public IPv4 address. Open to the internet: TCP 80 and 443, with nothing else listening on them,
  and UDP 47812, through which computers and phones join the platform's private network.
- Outgoing, it must reach these addresses, some of which send a download on to another host:
  - the sources and releases: GitHub (`github.com`, `release-assets.githubusercontent.com`);
  - the domain: `api.hetzner.cloud` and Let's Encrypt;
  - base images: Docker Hub, `quay.io`, `registry.access.redhat.com`, `mcr.microsoft.com`;
  - packages of a language: Maven Central (`repo.maven.apache.org`, `repo1.maven.org`),
    `registry.npmjs.org`, `proxy.golang.org`, `sum.golang.org`, `pypi.org`,
    `files.pythonhosted.org`;
  - tools the image builds download: `go.dev`, `dl.google.com`, `services.gradle.org`,
    `packages.adoptium.net`, `deb.nodesource.com`, `download.docker.com`, `download.eclipse.org`,
    `cdn.playwright.dev`, `more.musl.cc`, `claude.ai`, `downloads.claude.ai`;
  - the speech model: `huggingface.co` and the hosts under `hf.co`;
  - the package mirrors of its distribution, and inside the image builds those of Debian, Ubuntu,
    Alpine and Red Hat's UBI.

**2. Its software**, in this order.

- systemd-resolved. Ubuntu has it. On Debian:

      sudo apt-get install -y systemd-resolved git
      sudo systemctl enable --now systemd-resolved
      sudo ln -sf /run/systemd/resolve/stub-resolv.conf /etc/resolv.conf
      resolvectl query github.com

  If the last command finds nothing, write `DNS=<your provider's nameserver>` under `[Resolve]` in
  `/etc/systemd/resolved.conf` and run `sudo systemctl restart systemd-resolved`.
- Docker CE with the buildx plugin, from Docker's own packages, and a user who may run `docker`.
  If Docker was there before systemd-resolved, run `sudo systemctl restart docker`.
- Docker Hub limits how many images one address may pull without an account, and the first builds
  pull many. With a Docker Hub account, run `docker login` as the same user before the run: the run
  takes that login over for its own builds. It takes no login that a credential helper keeps.
- The server must not belong to a Docker swarm; the run makes its own. With several addresses, run
  `docker swarm init --advertise-addr <the public IPv4>` yourself.

**3. The domain.**

- In the Hetzner Cloud Console (`console.hetzner.cloud`), make a project with a DNS zone for the
  domain, and point the domain to Hetzner's nameservers at your registrar. The zone holds no
  wildcard and none of your own records.
- In the same project, make an API token with read and write access. A token of the old DNS Console
  (`dns.hetzner.com`) does not work.
- Do not look up any name under the domain before the run has written it. A resolver remembers for
  up to an hour that a name does not exist, and the run then waits.

**4. The Android signing key.** The platform releases an Android app, and an app can only be updated
with the key that signed it first. Make the key once, in a directory you keep, such as `~/qits-keys`
(`keytool` is in the package `default-jre-headless`):

    openssl rand -hex 32 > qits-android-signing.password
    keytool -genkeypair -storetype PKCS12 -keystore qits-android-signing.p12 \
      -storepass:file qits-android-signing.password \
      -alias qits -keyalg RSA -keysize 4096 -validity 18250 -dname "CN=qits"
    chmod 600 qits-android-signing.*

Copy both files to a safe place outside the server.

The other way is `QITS_ANDROID_SIGNING_KEY=new` with `QITS_ANDROID_SIGNING_KEY_OUT=<directory>`. The
platform then makes the key, and the run stops on purpose after `seed-deploy-release`, hours in. Copy
the two files away, set the two paths in `.env` as below, delete the `_OUT` line and run again.

**5. The settings.** Make a directory for the run and in it a file `.env`:

    QITS_DOMAIN=<domain>
    QITS_PUBLIC_IP=<the server's IPv4>
    QITS_DNS_HETZNER_TOKEN=<token>
    QITS_ACME_MODE=production
    QITS_ANDROID_SIGNING_KEY=/home/<you>/qits-keys/qits-android-signing.p12
    QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE=/home/<you>/qits-keys/qits-android-signing.password

`QITS_ACME_EMAIL` is optional; it is `hostmaster@<domain>` unless you set it.
`QITS_EDGE_READY_TIMEOUT` (1800 seconds) bounds the waits for the certificate, the registry and the
names.

**6. The run**, in that directory:

    git clone https://github.com/QuicklyIterateTheSoftware/qits-bootstrap-cli.git
    ./qits-bootstrap-cli/bootstrap.sh bootstrap

It first checks the CPUs, `/dev/net/tun`, systemd-resolved and the key, and names everything that is
wrong at once. Memory is checked a few minutes later. Watch the progress at
`http://<the server's IPv4>`, not at the domain's name.

**7. The first login.** The login page, `https://idp.qits.<domain>/idp/register`, is private: it
answers only inside the platform's network, and joining that needs an account. The server itself is
inside, so go through it with SSH. The closing report prints these steps with your values:

1. On your own computer, run `ssh -N -D 1080 <user>@<the server's IPv4>` and leave it open.
2. Open a browser that sends its traffic and its name lookups through it:
   `google-chrome --user-data-dir="$HOME/qits-first-login" --proxy-server=socks5://127.0.0.1:1080`.
   In Firefox: Settings, Network Settings, Manual proxy, SOCKS Host `127.0.0.1`, Port `1080`,
   SOCKS v5, and tick "Proxy DNS when using SOCKS v5".
3. There, open the login page and register with the one-time token from the report. This user is an
   admin. On a certificate warning, stop: the Let's Encrypt certificate is not there yet.
   Registering then opens `https://qits.<domain>/`, where no app answers yet. That is expected: the
   web app, qits-landing-app, is not part of the bootstrap.
4. On the server, run the two commands of the report. The first shows the id of your user, the second
   mints an onboarding token for that id. Mint one for each computer or phone; it works once, within
   24 hours.
5. Redeem it. On Linux with Docker, run `curl -fsSL https://public.qits.<domain>/onboarding | sh`
   there and paste the token when it asks. That installs the `qits` CLI, joins the private network and
   prints the command to sign in; a browser needs the proxy configuration
   `http://127.0.0.1:47813/proxy.pac`. On any other computer or phone, install the WireGuard app, open
   the `pageUrl` from the answer there and import the config the page makes. You then need neither SSH
   nor its proxy.

The register token does not expire. It is also `IDP_REGISTER_TOKEN` in
`qits-qits/.qits-bootstrap.env`. If the run could not mint one, or it is lost, the report has the
command that mints another.

**Running again.** After a failure, correct the cause and run the same command. It goes through all
phases again. Finished ones are skipped or end quickly: images come from Docker's build cache, and
releases that are done are not repeated. A release request that had failed is rerun once.

- Do not merge anything to `main` of any repository, on GitHub or on the platform, while a trial
  goes on. Each start reads the mains again, and a changed one is another commit to release.
- Never delete `qits-qits/.qits-bootstrap.env`: it holds the platform's passwords and the key that
  seals the signing key.
- Never delete the volume `qits-certificates-ca`. Let's Encrypt gives only about 5 certificates a
  week for the same names.
- Once `seed-deploy-artifacts-goservice` has passed, `registry-ready` proves the registry through the
  server's `qits0` tunnel, and joins the server to it first if it is down.
- `deployment-settings` writes its settings again from `.env`. A value you changed on the platform for
  one of them is overwritten, so change it in `.env` too.

**Starting over.** The simplest way is a freshly installed server and an empty zone; it costs one of
those certificates. On the same server (not tried yet):

1. `./qits-bootstrap-cli/bootstrap.sh unwrap --with-data-volumes`. It keeps the certificate;
   `--with-volumes` deletes that too, and `--dry-run` only lists.
2. `sudo systemctl disable --now qits-node-tunnel && sudo rm -rf /etc/qits/node-tunnel`. Otherwise the
   dead tunnel goes on answering for the domain's names.
3. Delete the records the platform wrote into the Hetzner zone.
4. Now delete `qits-qits/.qits-bootstrap.env`. Keep the signing key.

The clones and the host settings (swap, memory pressure, TCP) stay, and do no harm.

**Pass criteria, per phase.** Each phase must pass (or skip with its stated reason); the checks
after the arrow are what to look at if it does not.

| phase | passes when | look at |
|---|---|---|
| `preflight` … `seed-image-*` | every seed image is built locally; no `seed-image-edge` phase exists | `docker images 'qits/*'` |
| `idp-clients` | every seed service's client exists, qits-certificates among them, none for qits-edge | the phase log |
| `acme-dns-secret` | a swarm secret `qits-dns-hetzner-token-<hash>` exists | `docker secret ls` |
| `compose-file` | the stack file has a `<env>-qits-certificates-goservice` block with `QITS_CERTIFICATES_ACME_WRITER: "true"`, the artifacts block publishes 443 in host mode, and no service is named `*-qits-edge` | the generated `docker-compose.qits.yml` |
| `seed-tls` | the volume `qits-certificates-seed-tls` exists, owned by 1001 | `docker volume inspect` |
| `registry-tls-handoff` | 443 is free for the seed registry | `ss -ltnp 'sport = 443'` |
| `seed-stack`, `seed-health` | qits-certificates answers `/certificates/q/health/ready`; `current/tls.crt` appears on the seed TLS volume within a minute, issued by the platform CA | `docker service logs qits_<env>-qits-certificates-goservice` |
| `dns-records` | `node.<domain>` A and `registry.qits.<domain>` CNAME are listed at Hetzner; skipped once the registry is deployed | the Hetzner console |
| `docker-anchor` | `/etc/docker/certs.d/registry.qits.<domain>/ca.crt` holds the platform CA | `openssl x509 -noout -subject -in …` |
| `registry-ready` | `/v2/` answers 401 over a trusted certificate, temporary or real; through `qits0` once the registry is deployed | `curl -v --cacert <that file> https://registry.qits.<domain>/v2/` |
| `images-publish`, `seed-images-publish` | every push succeeds from the host's dockerd | the phase log; `x509` errors mean the anchor is missing |
| `deployment-settings` | qits-certificates' writer, mode and e-mail rows are written; no `qits-edge` row | `qits deployments settings` |
| `certificate-ready` | qits-certificates holds a Let's Encrypt certificate for the platform's names | `docker service logs qits_<env>-qits-certificates-goservice`: `public certificate ACME order failed` and its `err=` |
| `seed-deploy-*` | each seed service runs as a deployment at its release tag, or the run stops there with the deployer's reason; `seed-deploy-certificates` keeps the CA (the anchor is unchanged) | `docker service ls` |
| `host-join` | `qits-node-tunnel` is active and reaches `100.96.0.1:53` | `journalctl -u qits-node-tunnel` |
| `seed-deploy-artifacts-goservice` | the seed registry twin is gone and the deployed registry (qits-artifacts-goservice) runs | `docker service ls` |
| `registry-tunnel` | `registry.qits.<domain>/v2/` answers 401 through the tunnel's resolver | the phase log; a 000 means qits-artifacts is not `ingress: direct` yet |
| `names-ready` | system, idp, projects and the registry answer through qits-dns's VIP | the phase log names each host's last answer |
| `target-*`, `plan-train`, `deploy-*` | the target connects, every train deploy turns green, and no `deploy-edge` phase exists | `qits release-request list --project=qits`, `qits deployments list --environment=<env>` |
| closing report | `tls: ISSUED … real Let's Encrypt certificate` | `openssl s_client -connect registry.qits.<domain>:443` shows a Let's Encrypt issuer |

**After the run.** `docker service ls` lists no `qits-edge`, `qits-edge-private` or
`qits-edge-overlay`. Every `tls: wildcard` service serves the Let's Encrypt certificate, and a
browser in the private network accepts `https://registry.qits.<domain>`.

## Status

**The only bring-up path there is.** The shell port is retired and its file is gone from the wrapper;
`bootstrap.sh` is the way in. No bare machine has run it yet.

**The 2026-08-08 rerun fixes are NOT yet proven by a real bootstrap.** The first prod bootstrap ran
that day and found three places where the CLI warned and moved on and a person finished the job by
hand with raw API calls: a stale RED run was read as an outcome instead of a reason to re-announce
the push, the seed deployer kept the configuration it had cached at its boot and deployed a qits-ci
without them, and nothing spelled `QITS_OBSERVABILITY_URL`, so every exporter dialled a name the
rename had killed. The validation rerun of those three then stopped at phase 8 with `port is
already allocated`: the seed store phases predate the skip-when-deployed rule the seed stack
already had. All four are fixed above and `./mvnw clean verify` is green; the gate is the next
rerun.

**The 2026-08-08 platform re-model reached a real platform** — one environment named `prod`, one
deploy ref (retired since), six renamed repositories, a platform plane of four, and qits-platform-edge in front of
the gateway. It got there with the three hand-recoveries above, so the re-model's own proof is the
same rerun the fixes are waiting on. The runs below are the pre-re-model ones.

- 2026-08-06: green bootstrap of the real platform in 22m29s, ten applications healthy, after
  15 fixes found by the proving runs. Warm cycle the same evening: `unwrap` 11s, `bootstrap` 3m29s.
- 2026-08-07: two `unwrap` + `bootstrap` cycles, the retirement's own proof. The first found the
  stale-CI-row bug (a red row from the evening before failed a phase in zero seconds). The second,
  run through the shim with that fixed, finished clean in 3m44s — 43 phases of 45, 2 skipped as
  already published, no phase warnings, all ten applications healthy, every gateway route serving,
  `/workspaces/` checked in a browser. `unwrap` removes the seed images but not docker's build
  cache, which is why the rebuilds behind that number cost seconds rather than minutes.
