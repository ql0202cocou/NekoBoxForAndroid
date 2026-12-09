# Neko patches on sing-box

This directory is a vendored copy of upstream
[SagerNet/sing-box](https://github.com/SagerNet/sing-box) **v1.14.8** plus the
NekoBox patch set (`1.14.8-neko-1`). The patches originate from
`MatsuriDayo/sing-box` (`aed32ee3066cdbc7d471e3e0415c5134088962df`,
`1.12.19-neko-1`); upstream NekoBox is unmaintained, so this fork maintains and
rebases the patches itself. When rebasing onto a newer upstream sing-box
release, re-apply or drop each patch below after checking whether upstream has
fixed the issue.

Functional neko commits (on top of the 1.12.x upstream base):

| Commit | Title | Notes |
|---|---|---|
| `a863df9b` | add boxapi | v2ray stats API used by the Android app (`boxapi/`). 1.14: `adapter.ConnectionTracker` gained `RoutedFlow` (L3 forwarding) — implemented in `boxapi/v2ray_stats_service.go` mirroring `experimental/v2rayapi/stats.go`. With stats disabled `NewSbStatsService` returns nil; `StatsService` returns a nil interface and, since 2026-12-06, `QueryStats` returns 0 instead of dereferencing it (libcore always enables stats, so this was latent). Pinned by `boxapi/v2ray_server_neko_test.go` (fork-added; panics without the check); the package is in `libcore.yml`'s race step |
| `6b4fdc8c` | nekoutils: add geoip geosite | `nekoutils/srs.go` helpers for libcore assets; `route/rule/rule_set_local.go` resolves `geoip:` / `geosite:` paths through those helpers before ordinary file loading, without a file watcher. **1.14.8**: upstream moved local rule-set file watching out of `NewLocalRuleSet` into `RuleSetUpdater` (`route/rule/rule_set_updater.go`, 581e45eb): one shared watcher for every referenced `LocalRuleSet` whose `path` is non-empty. The geo branches return before `path` is set, so geo rule-sets are still never watched (and never make the updater non-nil on their own). Pinned by `route/rule/rule_set_local_neko_test.go` (fork-added in 1.14.8-neko-1; the package is in `libcore.yml`'s race step): geo rule-sets keep an empty `path` and give a nil updater, a file rule-set (control) is handed to it. Mutation checks: setting `path` before the geo branches fails the test; dropping the `geoip:` branch fails it and 39 of the geo-using `TestGoldenConfigsInitialize` cases in libcore (`open .../geosite:category-ads-all: no such file or directory`) |
| `7cf44f37` | nekoutils: add selector callback | `nekoutils/callback.go`, group selector callback |
| `721602a8` | dialer: add DoNotSelectInterface | dialer option to skip VPN interface selection. Regression tests (with the neko-2 entry points below): `common/dialer/default_neko_test.go` (fork-added, part of the patch artifact) builds a `DefaultDialer` with a network strategy but no network manager, so any of the four entry points taking the interface-selection path panics on the nil manager |
| ~~`0bc13363`~~ | ~~temp fix gvisor close~~ | **removed 2026-08-28**: upstream sing-tun's `GVisor.Close()` already contains the same fix (`Attach(nil)` + `CleanupEndpoints().Abort()`), and the patch's `unsafe.Pointer` field punning no longer matches sing-tun's `GVisor` layout (extra fields), so the punned `stack` was always nil — dead code that would read a garbage pointer on the next layout change |
| `d294d39b` | outbound/vless: disable flow when mux is enable | still unaddressed upstream as of 1.14.8 (`protocol/vless/outbound.go` unchanged in 1.14.7 and 1.14.8; 1.14.5 only passes `DomainResolver` to the TLS client and skips the TLS dialer when no TLS config is built; the flow / multiplex handling is unchanged) |
| `44169a9b` | fix needCacheFile | `box.go` creates the cache service only when `experimental.cache_file` is present and enabled; a Clash API configuration alone does not enable it. 1.14.1: upstream itself removed the `|| options.PlatformLogWriter != nil` clause from `needClashAPI` (clash mode separation); the patch now only removes it from `needCacheFile`. 1.14.2-neko-1: the same clause also moved into the condition that creates `trafficcontrol.Manager` + `clashmode.Manager`; libcore always passes `PlatformLogWriter`, so both were always created — one more tracker per connection plus retained closed-connection metadata, though the app only reads them with the Clash API on. The patch drops the clause there too (back to the 1.14.0 condition `needClashAPI \|\| needAPIService`); without a clash mode manager, `clash_mode` rule items simply never match, and the app never emits them. 1.14.3: upstream rewrote `New` / `Start` / `Close` around a lifecycle scope, but both patched conditions are unchanged lines and the hunks applied as they were. 1.14.4: `trafficcontrol.NewManager` lost its `outboundManager` argument on the line after the second patched condition, so that hunk was rejected and re-applied by hand; the condition itself is unchanged upstream. 1.14.5 / 1.14.6 move the outbound / DNS manager initialization and add rule-action validation further down in `New`; both patched conditions and their neighbours are unchanged and the hunks applied as they were. `box.go` is unchanged in 1.14.8. Pinned by `TestBoxInstanceOptionalServicesNeedExplicitConfig` in `libcore/box_test.go` (minimal config registers neither the cache service nor the traffic manager and leaves no `cache.db`; positive controls for `cache_file` / `clash_api`). Mutation check (repeated on 1.14.3): with either clause restored the other box tests still pass and only leave a `cache.db` in the working directory (the cache service then also restores the selector's stored choice on start); the new test fails on it |

Accepted upstream behavior (no patch):

- Doze and WireGuard: since 1.14.1 the WireGuard endpoint only reacts to
  `NetworkPause`/`NetworkWake`, while libcore's `Sleep()` sends `DevicePause`,
  so a WireGuard tunnel no longer goes down in doze. Kept as upstream: sending
  `NetworkPause` from `Sleep()` would also affect every other listener of that
  signal, and the battery cost is unmeasured (reasoned small: Go timers do not
  wake a deep-sleeping device, keepalives only go out in maintenance windows).
  Revisit with measurements if battery complaints show up.
  Re-checked on 1.14.4 (source): sing's default pause manager (sing
  5dc452e537bf) now keeps a single "active" channel closed only while
  neither the device nor the network is paused, and gained
  `WaitActiveContext`; the WireGuard endpoint still reacts only to
  `EventNetworkPause` / `EventNetworkWake`, but now runs `Down()` / `Up()`
  in a goroutine under a state lock, following `IsNetworkPaused()`
  (cc022098). The pinned wireguard-go (e4d85ef2ed38) now measures keypair
  and handshake ages in wall-clock time including sleep (keys older than
  `RejectAfterTime` after a long doze count as expired and trigger a new
  handshake) and its timers wait in `WaitActive` before firing instead of
  after. Neither closes a connection on `DevicePause`, so the conclusion
  above stands. Re-checked on 1.14.8 (source): sing 46da6330808e does not
  touch `service/pause`, wireguard-go stays at afd160a056dc, and
  `transport/wireguard/` is unchanged. Re-checked on 1.14.7 (source): sing fdbcdfd4788f does not
  touch `service/pause`, wireguard-go stays at afd160a056dc, and
  `transport/wireguard/` is unchanged. Re-checked on 1.14.6 (source): sing db09250ecaed's
  `service/pause` is byte-identical to 5dc452e537bf, wireguard-go
  afd160a056dc only changes `StdNetBind`'s port choice, and the endpoint's
  pause handling is unchanged.
  Re-checked on 1.14.3 (source): sing's `service/pause` is byte-identical
  between the sing versions of 1.14.2 and 1.14.3, and the WireGuard endpoint
  (`transport/wireguard/endpoint.go` `onPauseUpdated`) still only handles
  `EventNetworkPause` / `EventNetworkWake`. `DevicePause` / `DeviceWake` still
  only flip the device-paused state that `WaitActive` (in sing-box only the
  WireGuard `ClientBind`'s receive back-off calls it — its `Send` stopped
  waiting in 1.14.3-neko-3 — plus every wireguard-go timer) and the urltest
  group's checks read;
  neither closes a connection. Idle-connection closing is new in 1.14.3
  (`Box.CloseIdleConnections` → `ReferenceManager.CloseIdleConnections`: idle
  mux sessions, idle QUIC/HTTP transport connections and idle DNS connections
  of every outbound / DNS server that implements
  `adapter.IdleConnectionKeeper`), but nothing inside sing-box calls it: only
  the official clients' `experimental/libbox/command_server.go` does, on
  `Wake()` after a sleep of at least two minutes (21ba30b8; 07130365 had
  called it on every `Pause()`), before `DeviceWake` (not on iOS). libcore
  does not call it, so in this app doze closes nothing; connections left
  stale by a long doze fail on their next use as before. Not adopted:
  harmless as is, and a time-based close on wake would need the same battery
  and reconnect measurements as above.
- Network pause and the interface monitor stub: since 1.14.2 (unchanged in
  1.14.3, where only cleanup moved into the start scope)
  `route/network.go` PostStart calls `dispatchInterfaceUpdateLocked`, which
  sends `NetworkPause` (and logs "missing default interface") when the
  default interface is nil, and only sends `NetworkWake` once one appears.
  libcore's `interfaceMonitorStub` always reports nil and drops callbacks
  (the default network is tracked on the Kotlin side), so the pause would
  latch: the WireGuard endpoint goes `Down()` and every wireguard-go timer
  blocks in `WaitActive`. Kept upstream unpatched; since 2026-10-20 libcore
  registers `noNetworkPauseManager` (`libcore/pause.go`) before `box.New`
  (`pause.WithDefaultManager` keeps an already registered manager): its
  `NetworkPause` / `NetworkWake` are no-ops, device pause passes through to
  the default manager. libcore has no other source of network pause, so this
  only drops the stub's spurious one. Before, `BoxInstance.Start()` sent
  `NetworkWake` after `Box.Start()` returned, which left the pause in effect
  during `Start`: the pause callbacks run synchronously, so the WireGuard
  endpoint went `Down()` inside `Start` and waited for wireguard-go timers
  and `ClientBind`'s back-off / `Send` parked in `WaitActive` (one `Send` even
  holding the device state lock), which only the wake after `Start` could
  release — `Start` never returned whenever a WireGuard endpoint could not
  connect at start, e.g. a chain hop behind an unreachable detour (reproduced
  on the host with one endpoint). Regression tests
  `TestBoxInstanceStartSwallowsNetworkPause` /
  `TestBoxInstanceStartLeavesNetworkAwake` (`libcore/box_test.go`) and
  `TestBoxInstanceWireGuardBehindDeadDetour` (`libcore/box_wireguard_test.go`;
  both new tests fail on the old code, the latter by `Start` not returning
  within 10 s). The one error line per start remains. Anything new in
  sing-box that calls `NetworkPause` must be checked against this: it is now
  swallowed too. Re-checked on 1.14.4: `route/network.go` only gained
  `FlushSystemDNSCache` (for inbounds that implement it; none on Android),
  the PostStart pause is unchanged. The endpoint's pause callback became
  asynchronous (see the doze entry), which would by itself remove the
  synchronous deadlock, but `noNetworkPauseManager` stays: it still drops
  the stub's spurious pause, and it embeds `pause.Manager`, so the new
  `WaitActiveContext` reaches the default manager unchanged. Re-checked on
  1.14.6: `route/network.go` and the PostStart pause are unchanged.
  Re-checked on 1.14.7: `route/network.go` gained a separate path for
  `default_interface` without `auto_detect_interface` (it watches that
  interface through the interface finder instead of the monitor); the app
  always sets `auto_detect_interface` (`ConfigBuilder` `initRoute`) and never
  `default_interface`, so it still takes the monitor path, and
  `dispatchInterfaceUpdateLocked` still sends `NetworkPause` when the
  default interface is nil. `noNetworkPauseManager` stays.
  Re-checked on 1.14.8: `route/network.go` is unchanged and no new caller
  of `NetworkPause` was added.
- Idle connections of unreferenced outbounds and DNS servers (new in 1.14.3,
  `route/reference.go`, fd9a076d / 07130365). After start and on every
  URL-test-history or clash-mode update (a selector switch notifies the
  history, which `box.go` always registers), the reference manager walks
  what is in use: route rules up to the first unconditional terminal rule
  (else also the default outbound), endpoints, NTP detour, referrer inbounds
  / services, and the DNS servers reachable from the DNS rules (else the
  default server), the outbounds' `domain_resolver` servers and the default
  domain resolver, plus each such server's dependencies and detour. A
  selector contributes only its current choice (`Selector.References()`;
  1.14.4 dropped `Now()` and reads the selected outbound directly, same
  result; `route/reference.go` is byte-identical to 1.14.3); other outbounds contribute their dependencies (detour chain).
  Every outbound / DNS server implementing `adapter.IdleConnectionKeeper`
  gets `SetKeepIdleConnections(referenced)`: an unreferenced one closes its
  idle mux sessions / idle QUIC or HTTP transport connections / idle DNS
  connections at once and later ones as soon as their last stream ends;
  active connections are untouched. An unreferenced DNS server without
  idle-connection support is `Reset()` once when it becomes unreferenced on a
  later update. For this app's graph (source reading, unmeasured): the
  selector `proxy`'s unselected members (and hops used only by them) are
  unreferenced — those with mux, a v2ray HTTP / gRPC / QUIC transport,
  hysteria / hysteria2 / TUIC, ssh or snell drop idle connections; switching
  the selection flips both sides through the history hook (libcore's
  selection callback resets all connections anyway). The loopback socks
  outbounds to Xray / mihomo, `direct`, `block`, http and WireGuard implement
  no keeper and are unaffected; `dns-group-N` servers are referenced through
  their DNS rules and keep their detour referenced; `neko-sequential`
  servers are referenced as `domain_resolver`s and keep their members
  referenced. The app's DNS rules do not depend on the selection or a clash
  mode, so no DNS server changes state at runtime and the one-time
  `Reset()` does not fire. Kept as upstream.
  1.14.5 (`route/reference.go`): an outbound's or endpoint's
  `domain_resolver` counts only while that outbound is referenced (before,
  every one was static), referrers also return DNS servers, and DNS rules can
  reference outbounds. Selector switches now also flip the `neko-sequential`
  servers that only unselected members use as `domain_resolver`: they become
  unreferenced, and the manager calls their `Reset()` once, which is a no-op
  in libcore. Their member `dns-group-N` servers stay referenced through
  their DNS rules, and `dns-local` stays referenced as the default domain
  resolver. Kept as upstream. `route/reference.go` is unchanged in 1.14.6,
  1.14.7 and 1.14.8.
- REALITY client: fixed self-reported version.
  `common/tls/reality_client.go` `ClientHandshake` writes a constant client
  version into the REALITY session id (`SessionId[0..2] = 1, 8, 2`, i.e.
  1.8.2 since v1.14.5; 1.8.1 before), whatever sing-box's own version is. Up
  to v1.14.4 it also filtered `X25519MLKEM768` out of the uTLS ClientHello's
  supported groups and key shares; v1.14.5 dropped that filter (39501357), so
  the ClientHello carries what the fingerprint template offers. v1.14.5 also
  verifies the camouflage certificate against the configured root pool and
  clock, and runs the camouflage request after a failed verification
  synchronously under the handshake context. v1.14.7 (4286dc61) runs that
  request in a goroutine under the box context, bounded by the handshake
  timeout, and returns at once; the error is now the variable
  `errRealityVerificationFailed` in `common/tls/client.go` with the same
  text, and `ClientHandshake` no longer closes the connection for it (the
  goroutine owns and closes it). The version bytes and key shares are
  unchanged; the canary test reads both files. v1.14.8 changes neither
  file nor uTLS (still v1.9.0-alpha.1); the canary passes unchanged.
  Measured on an emulator (2026-11-30, the vendored 1.14.6-neko-1 command
  line built from libcore's module graph, an Xray v26.11.9 server in a
  separate process; `experiments/core-probe/xray/vision` VT-11 plus ad-hoc
  variants): the chrome, firefox and safari fingerprints connect (randomized
  connected too, but a single random draw is no capability claim; its
  weights always offer the group and share, see "Randomized uTLS"); ios and
  edge, whose templates lack `X25519MLKEM768`, are forwarded to the
  camouflage target, as Xray clients with those fingerprints are. With the
  server's `minClientVer` at 1.8.2 the chrome client connects, at 1.8.3 or
  26.3.27 it is rejected.
  Effects on Xray's REALITY server:
  - Since Xray v26.9.8 (xtls/reality 8cdf7bf9) the server requires an
    `X25519MLKEM768` key share placed before `X25519`, with no operator
    switch. On either core only fingerprints whose template offers it pass.
    1.14.2 to 1.14.4 failed with every fingerprint (measured 2026-10-06 and
    2026-10-16 against v26.9.30 / v26.10.10 servers).
  - Any `minClientVer` above 1.8.2 rejects sing-box. Xray v26.3.27 accepts it
    by default; Xray v26.7.11 to v26.7.28 defaulted `minClientVer` to 26.3.27
    (source only, commit af7eb680). Xray clients report their own version.
  - A rejected hello is treated as a stranger and forwarded to the camouflage
    site. sing-box then fails with `reality verification failed` when the
    camouflage site's certificate is trusted (the usual case for a public
    target), or with an x509 error (`certificate signed by unknown
    authority`) when it is not.
  Kept upstream unpatched: the version bytes are part of the REALITY
  handshake, and reporting a newer one would claim to be a client this code
  is not. The app handles it on the Kotlin side (automatic core selection
  keeps REALITY nodes on Xray when Xray can fully express them; the sing-box
  error gets a hint naming the fingerprint and `minClientVer` causes). On
  every sing-box upgrade re-read `common/tls/reality_client.go` (the version
  bytes, any curve / key share rewriting, the `reality verification failed`
  text), compare it with the newest Xray server's requirements on the
  ClientHello (key shares, default `minClientVer`), and revisit this entry
  and the app's hint; the canary test `libcore/reality_client_canary_test.go`
  fails when those pieces change.

The `1.12.x-neko-1` commits only bump `constant/version.go` and carry no code
changes.

Additional patches maintained by this fork (not from MatsuriDayo):

| Patch | Notes |
|---|---|
| dns: rule action `fallback` | `option/rule_action.go` (`DNSRouteActionOptions.Fallback`, JSON `fallback`), `route/rule/rule_action.go` (`RuleActionDNSRoute.Fallback`), `dns/router.go`: when a DNS query routed by a rule with `fallback: true` fails, matching continues at the next DNS rule instead of returning the error. Any non-success rcode counts as a failure, so a split-horizon server is never the final word. Used by the Android app to implement ordered multi-server fallback for per-group proxy-server nameservers. Since the `domain_resolver` migration (2026-09-10), outbound resolution no longer walks DNS rules — it binds to libcore's `neko-sequential` transport instead — so this patch only serves user-hijacked queries that match a `dns-group-N` rule. **1.14 rebase**: the DNS router was rewritten around a rule-walk state machine shared by `Exchange` and `Lookup`; the patch now marks the walk's pending exchange (`dnsPendingExchange.fallback`) and, on failure (skipping context cancellation), advances `state.ruleIndex` and re-enters the walk in `resumeExchangeWithRules`. `exchangeWithRulesAsync`'s direct-`ExchangeAsync` fast path is bypassed for fallback rules. Armed/speculative race paths (unused by the app) do not fall back. Also unused by the app and kept as is (2026-12-06): in the rule walk, `finishPendingExchange` cancels every other in-flight evaluate future before waiting for the fallback rule's query; after a fallback the walk continues with those cancelled futures, so a later `match_response` / `respond` rule sees `context.Canceled`. The legacy paths the app runs have no such futures. **Legacy mode (neko-3)**: any DNS rule action carrying `strategy` puts the whole router in legacy DNS mode (`resolveLegacyDNSMode`), and every `dns-group-N` rule the app emits carries one, so the app always runs `exchangeLegacy` (also behind `ExchangeAsync`) and the legacy `Lookup` loop, never the rule walk. neko-1/neko-2 patched only the walk, so fallback was dead in the app; neko-3 adds the same check to both legacy paths (`isDNSFallbackRule`, failure = error or non-success rcode, skipped once ctx is done; in `Lookup` a non-success rcode already surfaces as `RcodeError`) and `continue`s, letting `matchDNS` resume at the next rule and finally the default server. Regression tests: `dns/router_fallback_test.go` (fork-added, part of the patch artifact); the `*Legacy*` cases build app-shaped rules (with `strategy`), assert legacy mode first, and fail with the neko-3 checks removed. |
| ~~router: lock `trackers`~~ | **removed in 1.14.2-neko-1**: `route/router.go`, `route/route.go` had wrapped upstream's unsynchronized `Router.trackers` in a `sync.RWMutex` (`trackersAccess`) because the app used to call `AppendTracker` (via `SetV2rayStats`) while the box was already routing. The app now installs the stats service before `box.start()` (`ProxyInstance.launch`), and libcore's `SetV2rayStats` ignores any call once the instance has left `boxNew` (`TestBoxInstanceSetV2rayStatsAfterStart`), so no append can race routing. Both files are back to upstream verbatim; the fork test `route/router_tracker_test.go` is gone with the patch. Re-add the lock only if a caller must append trackers after start. |
| ~~router: tracker read locks unlock via `defer` (neko-2)~~ | **removed in 1.14.2-neko-1** together with the lock above (it only restructured the `trackersAccess.RLock()` sites). |
| dialer: interface-selection entry points honor `DoNotSelectInterface` (neko-2; `ICMPControl` since 1.14.4-neko-1) | `common/dialer/default.go`: `DialParallelInterface`/`ListenSerialInterfacePacket` are public and accept an explicit `strategy`; `DialContext`/`ListenPacket` check `DoNotSelectInterface` first, but these two did not, so a future upstream caller passing a non-nil strategy would silently get interface selection — which conflicts with Android VPN protect semantics (libcore sets `DoNotSelectInterface = true` in `init`). Both now fall back to the plain dial/listen path when `DoNotSelectInterface` is set. 1.14.4 replaced `DialerForICMPDestination` (plain dialers) with `ICMPControl()`, which appends the serial interface-binding control whenever a network strategy is set (`protocol/direct/outbound.go`, ICMP echo through `direct`); it now returns the plain control when `DoNotSelectInterface` is set. `TestDoNotSelectInterfaceICMPControl` (in the same fork test file) calls the returned control with a strategy but no network manager (the selection path dereferences the manager before it touches the socket, so no socket is needed); with the check removed it panics on the nil manager. The app sets no network strategy, so this is a guard, not a behavior change. **1.14.5 rebase**: upstream renamed the entry points to `DialParallelNetwork` / `ListenSerialNetworkPacket` (both public, now also taking the resolved destination addresses; route rules' `network_strategy` reaches them through `route/conn.go`) with a private `listenSerialInterfacePacket`, and gates every one on `canUseNetworkStrategy` (cleared after an `EPERM` on legacy Xiaomi systems). The four hunks were rejected and re-applied by hand: `DialContext`, `ListenPacket`, `DialParallelNetwork` (an explicit strategy is dropped, then dialing goes through `DialContext` per address) and `listenSerialInterfacePacket` check `DoNotSelectInterface` in the same condition; `ICMPControl` applied unchanged. The fork test now sets `canUseNetworkStrategy` (as `NewDefault` does), otherwise upstream's own gate would skip selection and the test would pass without the patch; mutation checks on 1.14.6 fail the dial and listen tests for each re-applied guard. **1.14.7 rebase**: upstream dropped the `interfaceType` / `fallbackInterfaceType` parameters (`DialParallelNetwork(ctx, network, destination, addresses, strategy, fallbackDelay)`, `ListenSerialNetworkPacket(ctx, destination, addresses, strategy)`); the `listenSerialInterfacePacket` hunk was re-applied by hand, the others applied as they were. |
| boxapi: `StatsService()` returns a nil interface when disabled (neko-2) | `boxapi/v2ray_server.go` (`SbV2rayServer` is never registered as an `adapter.V2RayServer` / lifecycle service; libcore only reads `StatsService()` and `QueryStats`, so its `Start() error` / `Close() error` no-ops were left as they are by the 1.14.3 lifecycle refactor): `NewSbStatsService` returns nil when `!Enabled`; boxing that into `adapter.ConnectionTracker` produced a non-nil interface wrapping a nil `*SbStatsService`, which would panic on the first routed connection after `AppendTracker`. `StatsService()` now returns a nil interface when the service is nil, and libcore's `SetV2rayStats` skips a nil tracker (`AppendTracker` itself does not reject nil). |
| SOCKS5 outbound declares an unspecified UDP ASSOCIATE source (1.14.2-neko-2) | `protocol/socks/outbound.go`. **Why**: sing's SOCKS5 client (`protocol/socks/handshake.go:90-107`, sing `87c33f17688f`, unchanged since v0.7.18 and still in sing db09250ecaed of 1.14.6, whose handshake changes only touch the server side, and in sing fdbcdfd4788f of 1.14.7, whose `handshake.go` is unchanged; its `client.go` only drops the handshake timeout) rewrites the UDP ASSOCIATE request's DST from the destination: a private (`IsPrivate`) IPv4 target is declared as `[::1]:0`, a private IPv6 target as `127.0.0.1:0` (public IPv4 → `0.0.0.0:0`, everything else → `[::]:0`). The datagrams actually leave from the dialing local address (127.0.0.1 towards the app's loopback external-core inbounds). Xray's socks inbound, rewritten in v26.6.x (≥ v26.6.22, source; measured on v26.9.30), accepts datagrams only from the declared source IP (the TCP peer's IP when `0.0.0.0` / `::` / a domain is declared); v26.3.27 and mihomo v1.19.32 do not check. One inbound UDP session opens one ASSOCIATE, declared from its *first* packet's destination, so a session whose first packet goes to 10/8, 172.16/12 or 192.168/16 is dropped as a whole — every later packet to any destination included — and Xray logs nothing, even at debug level. (Private IPv6 only worked by accident: `127.0.0.1` happens to be the real source.) **What**: for SOCKS5, `ListenPacket` and `DialContext(udp)` (so also `udp_connect` and UDP DNS through the outbound as a detour) go through the outbound's own `associate`, a copy of the UDP branch of sing's `Client.DialContext` that hands `ClientHandshake5` the unspecified address, written as `[::]:0`; the original destination still goes to `socks.NewAssociatePacketConn`, which uses it for `Write` and `RemoteAddr()`. Replacing the destination before calling sing's client would have been shorter but would point `Write` / `RemoteAddr()` at `[::]:0`. **Scope**: every SOCKS5 outbound, including user-made SOCKS5 nodes: for a public IPv4 target the declared DST changes from `0.0.0.0:0` (atyp 1) to `[::]:0` (atyp 4) — sing already declared `[::]:0` for domain, loopback and public IPv6 targets, so servers that worked with sing-box UDP already handle it. A family-matched declaration (`0.0.0.0:0` for IPv4 targets, keeping atyp 1) was considered on 2026-12-06 and not adopted: `ClientHandshake5` rewrites every non-global address, `0.0.0.0` included, to `[::]:0`, so it would take a stand-in public IPv4 that relies on that rewrite or a copied handshake, for a risk no server has shown. UoT (CONNECT, no ASSOCIATE), socks4 / 4a (still `socks4: udp unsupported`) and TCP are unchanged; the number of ASSOCIATE requests is unchanged (one per session). **Evidence**: emulator loopback against Xray v26.9.30, v26.3.27 and mihomo v1.19.32 (captured requests; failure before / success after; all three servers × three targets, ASSOCIATE count and lifetime; `udp_connect` keeps writing to the original target). Regression test `protocol/socks/outbound_neko_test.go` (fork-added, part of the patch artifact): a fake SOCKS5 server asserts the declared DST is `[::]:0` and the first datagram's header is the original destination, for 8 targets × `ListenPacket` / `DialContext(udp)`; 10 subtests fail without the patch. The same file pins the error paths copied from sing (both entry points): `TestUDPAssociateAuthFailureClosesTCP` (the server answers the RFC 1929 auth with `01 01`; the call fails and the TCP control connection is closed) and `TestUDPAssociateContextDoneClosesTCP` (the server never answers the ASSOCIATE request; the call returns `context.DeadlineExceeded` and the TCP connection is closed); both fail when the `tcpConn.Close()` after a failed handshake and the context handling are removed. **Upstream**: sing's private-address branch looks inverted (and same-family loopback would still be wrong for a remote server). Not reported upstream (this project reports nothing upstream); drop this patch if a future sing declares an unspecified (or the real local) address. Re-checked on 1.14.8: sing 46da6330808e leaves `protocol/socks/` untouched (it changes `common/udpnat2`, `common/uot/conn.go` and `service/filemanager`), so `ClientHandshake5` still rewrites a private destination and `associate` still matches `Client.DialContext`. |
| SOCKS / HTTP outbound handshake deadline (1.14.7-neko-2) | `protocol/socks/outbound.go` (`DialContext`, `ListenPacket`), `protocol/http/outbound.go` (`DialContext`). **Why**: up to 1.14.6 both outbounds bounded the proxy handshake with `C.TCPTimeout` (15 s; sing's `Client.SetHandshakeTimeout` / `http.Options.HandshakeTimeout`). 1.14.7 removed both settings (67e6c92c) and sing fdbcdfd4788f removed the mechanism, so only the TCP connect timeout (5 s) is left. The app reaches every external core (Xray, plugins) through a SOCKS outbound to a loopback inbound; a core that accepts TCP but never answers the greeting (starting, wedged) now holds each connection until the box stops instead of failing after 15 s. **What**: each entry point wraps its context in `context.WithTimeout(ctx, handshakeTimeout)` (`C.TCPTimeout`) for the whole call — connect plus handshake, including UoT, socks4 resolution and the fork's `associate`, which never had a deadline. sing's `socks.Client` / `http.Client`, `uot.Client` and `associate` all detach from the context before returning (`context.AfterFunc` stopped), so the returned connection outlives the deadline. Differences from 1.14.6: the deadline is a budget for the whole call, counted from the entry point — it also covers the TCP connect (through a `detour` chain, the front hops too), server-name resolution and, for `N.DialSerial` over several addresses, all attempts; 1.14.6 gave the handshake alone 15 s after the connect. **Verification**: `protocol/socks/outbound_neko_test.go` `TestHandshakeTimeoutOnSilentServer` (a server that accepts and never answers; TCP CONNECT, `DialContext(udp)` and `ListenPacket` return `context.DeadlineExceeded` with the deadline shortened to 200 ms) and `TestHandshakeTimeoutSparesEstablishedAssociation` (after a successful ASSOCIATE the TCP control connection stays open past the deadline and a datagram still arrives); `protocol/http/outbound_neko_test.go` `TestHandshakeTimeoutOnSilentServer` (fork-added file). Mutation checks: without the deadline the silent-server tests hang until their 5 s guard; with `associate` left bound to the context the control connection closes and the second test fails. Both packages are in `libcore.yml`'s race step. **Upstream**: removed on purpose in 1.14.7; not reported upstream. On every upgrade re-check whether upstream restores a handshake deadline (then drop this patch) and that the wrapped clients still detach from the context before returning. Re-checked on 1.14.8: `protocol/socks/` and `protocol/http/` are unchanged, no deadline came back; sing 46da6330808e leaves `protocol/socks/`, `protocol/http/` and `common/uot/client.go` unchanged (its `common/uot/conn.go` now writes the UoT header into the packet's front headroom, see the 1.14.7 → 1.14.8 rebase note). |
| Selector: `SelectOutbound` serialized (1.14.7-neko-3) | `protocol/group/selector.go` (`selectAccess`, `SelectOutbound`). **Why**: `SelectOutbound` swaps `selected` atomically and then calls the fork's `nekoutils.Selector_OnProxySelected` with its own `tag`, unlocked. Two concurrent switches A→B and A→C can swap B, swap C, then call back C before B; the app settles title, `selectedProxy` and the traffic attribution of `proxy` (`TrafficLooper.selectMain`) in callback order, so it shows and counts B while traffic goes through C until the next switch. The app reaches this with two quick UI selections (`BaseService.reload` calls `box.selectOutbound` on the multi-threaded Default dispatcher) or a UI selection racing a Clash API one. **What**: a `sync.Mutex` held from the swap through the callback (and the cache-file store / interrupt in between), so callbacks arrive in swap order; an unknown tag still returns `false` without taking it. `DialContext` / `ListenPacket` / `Selected` keep reading `selected` lock-free. The callback runs synchronously into libcore (`Libcore.resetAllConnections` takes `BoxInstance.access`); `BoxInstance.SelectOutbound` deliberately holds no `access` and `Close` never calls `SelectOutbound`, so no cycle. **Verification**: `protocol/group/selector_neko_test.go` (fork-added): `TestNekoSelectorCallbackOrderFollowsSwapOrder` parks the B callback until the C callback runs or 500 ms pass and requires the last callback to name the selected outbound (without the lock: callbacks `[c b]`, selected `c`, 3/3 runs); `TestNekoSelectorConcurrentSelect` switches from 8 goroutines while dialing under `-race` (a smoke test; the ordering bug is not a data race, so it passes without the lock too). The package is in `libcore.yml`'s race step. **Upstream**: upstream has no callback; its cache-file store has the same unordered writes, which the app never enables (`experimental.cache_file` is not emitted). Not reported upstream. On every upgrade re-check `SelectOutbound`'s body and that the callback still runs after the swap. Re-checked on 1.14.8: `protocol/group/` is unchanged. |
| WireGuard start error carries no key material (1.14.3-neko-2) | `transport/wireguard/endpoint.go` `Start` (its only user is the `wireguard` endpoint, `protocol/wireguard/endpoint.go`). **Why**: when `IpcSet` fails, upstream returns `E.Cause(err, "setup wireguard: \n", ipcConf)`, and `ipcConf` is the whole UAPI text: the hex of the private key and of every peer's public key and pre-shared key (plus endpoints and allowed IPs). libcore's `Start` error goes into the app's log and into the start-failure message on screen (`BoxInstance` → `BaseService`), so one malformed key (e.g. 31 bytes, which `NewEndpoint`'s base64 decoding accepts) put every key of the profile into the log and the UI. **What**: the error is now `E.Cause(err, "setup wireguard")`. The pinned wireguard-go (`sagernet/wireguard-go` v0.0.8-0.20261022215841-e4d85ef2ed38 since 1.14.4 and afd160a056dc since 1.14.6, `device/uapi.go` unchanged from 6731c7387c81, `IpcSetOperation`) names the failing field (`failed to set private_key`, `failed to get peer by public key`, `failed to set preshared key`) and wraps `loadExactHex`'s errors (`hex string does not fit the slice`; `encoding/hex`'s odd-length / invalid-byte errors cannot occur because the values are this file's own `hex.EncodeToString` output) without the value; the values it does echo (endpoint, allowed IP, keepalive, replace flags, unknown key names, an unparsable line — impossible here, every generated line has `=`) are not secret. `IpcSetOperation` also logs the same text (`device.log.Errorf`, forwarded to the endpoint's logger), which is therefore clean too. Diagnostics lost: with several peers the error no longer shows which peer failed. **Verification**: regression test `transport/wireguard/endpoint_neko_test.go` (fork-added, part of the patch artifact) builds the endpoint through `NewEndpoint` in system mode (without gVisor the system device does nothing until `Start`, so no root and no build tag), swaps in a fake TUN device, and makes `IpcSet` fail with a 31-byte private / public / pre-shared key in turn; it asserts that the `Start` error names `setup wireguard` and the failing field and that neither the error nor the endpoint's log contains any of the three keys (hex or base64). With upstream's line restored all three subtests fail. The package is in `libcore.yml`'s race step. **Upstream**: unfixed as of 2026-12-02 — the same line is in v1.14.3, v1.14.4, v1.14.6, v1.14.7, and was in the `stable` and `testing` branches and v1.15.0-alpha.12 on 2026-10-16. Not reported upstream (this project reports nothing upstream). On every upgrade re-check that line and the `IpcSetOperation` error texts of the pinned wireguard-go (a `%v` / `%q` of a key value would leak again); drop this patch once upstream stops echoing `ipcConf`. Re-checked on 1.14.8: `transport/wireguard/` is unchanged and wireguard-go stays at afd160a056dc. |
| dns: legacy mode only routes A / AAAA queries to fakeip (1.14.7-neko-4) | `dns/router.go` (`exchangeLegacy`, `isFakeIPQuery`). **Why**: every DNS rule the app generates carries `strategy`, so the router runs in legacy mode, and with FakeDNS on (the default) a query from `tun-in` first hits a `dns-fake` rule that has no query-type condition. `fakeip.Transport.Exchange` only answers A / AAAA and returns an error for anything else (HTTPS, TXT, SRV, MX…); `route/dns.go` `HijackDNSPacket` writes nothing back on an exchange error, so the client waits for its own timeout. Emulator (Android 17, `ddcb1373`, VPN up, queries to the tunnel DNS 172.19.0.2): A / AAAA 1–2 ms, HTTPS / TXT / SRV / MX 10 s timeouts; the ECH HTTPS-record lookup of the subscription fallback waited about 5 s. The config-level fix (`query_type: ["A","AAAA"]` on the fakeip rules, as in upstream's migration examples) does not work in legacy mode: a rule with `query_type` disables legacy mode while the `strategy` rules require it, and `resolveLegacyDNSMode` rejects the config (`9e0cbb21`, reverted in `587e8389`; the service could not start). **What**: `exchangeLegacy` passes `allowFakeIP = isFakeIPQuery(message)` (A / AAAA in the first question, the same test as `fakeip.Transport.Exchange`) to `matchDNS` instead of `true`, so other query types skip fakeip rules and fall through to the next matching rule (the app puts the same-condition `dns-remote` rule right after every per-rule fakeip rule; the built-in `tun-in` rule is followed by `final`). Address-limit handling (`isAddressQuery`, which also counts HTTPS) is unchanged. The new-mode rule walk (`exchangeWithRules`) is untouched: the app never runs in new mode, and new-mode configs can use `query_type`. `Lookup` already passes `allowFakeIP = false`. **Verification**: `dns/router_fakeip_neko_test.go` (fork-added) builds the app's legacy rule shape (fakeip rule, then remote, both with `strategy`): A is answered by fakeip; HTTPS / TXT / SRV / MX through `Exchange` and HTTPS through `ExchangeAsync` reach the remote transport and never fakeip. With `true` restored both skip tests fail. The `dns` package is in `libcore.yml`'s race step. **Upstream**: upstream expects `query_type` on fakeip rules (new mode); not reported upstream. On every upgrade re-check `exchangeLegacy`'s `matchDNS` call and `fakeip.Transport.Exchange`'s accepted types; drop this patch once the app migrates its DNS rules off legacy `strategy`. Re-checked on 1.14.8: `dns/` (router and `transport/fakeip`) is unchanged. |
| WireGuard uses `StdNetBind` only for a fixed `listen_port` (1.14.3-neko-3) | `transport/wireguard/endpoint.go` `Start` → `stdNetBindListener`. **Why**: upstream picks wireguard-go's `conn.StdNetBind` whenever the endpoint's dialer implements `dialer.UDPListener`, i.e. for every endpoint without `detour`. On linux / android its `BatchSize()` is `conn.IdealBatchSize` (128), and the pinned wireguard-go (`sagernet/wireguard-go` v0.0.8-0.20260929150556-6731c7387c81; unchanged in e4d85ef2ed38 of 1.14.4 and afd160a056dc of 1.14.6: `IdealBatchSize` is still 128 and the routines' preallocation is the same) preallocates a full batch per routine for the device's lifetime: `RoutineReadFromTUN` takes 128 outbound elements of `MaxMessageSize` (65535, on android too: `device/queueconstants_android.go`) from sing's buffer pool, and each of the two `RoutineReceiveIncoming` (IPv4, IPv6) takes 128 `GetMessageBuffer()`s — about 24 MB of Go heap per endpoint. A selector group of 50 WireGuard members thus allocated ~1.2 GB per start (host heap profile while running: 789 MB in `PopulatePools.func3` + 399 MB in `buf.newDefaultAllocator`). The pages start out untouched, but the live heap doubles the GC goal (GOGC=100), so a stopped run's buffers are not collected for a while, and once they are, their spans are zeroed on reuse and become resident; android builds of Go also default to `MADV_FREE` (`runtime/runtime1.go` sets `madvdontneed=1` only for `GOOS == "linux"`), so released pages keep counting in RSS. Emulator (Android 17, 4 GB), 50-member selector, start / stop rounds: `:bg` RSS 283 → 325 → 351 MB, then 1.56 / 2.12 / 2.4 GB in rounds 4–6 (proxy-only; VPN mode alike, start timeout in round 5). Not a reference leak: after a stop goroutines and sockets are back at baseline and two GCs bring the heap back to ~4 MB. **What**: only an endpoint with `listen_port` (it must listen on that port) keeps `StdNetBind`; every other endpoint takes the `ClientBind` path that endpoints with `detour` already used (batch 1: one 64 KB buffer each way). The app never emits `listen_port` (`WireGuardFmt.kt`). Upstream's `SetSinglePeerMode` branch in `Start` requires `ListenPort == 0`, so it is unreachable under this patch; it is left in place to keep the diff against upstream small. Lost on those endpoints: `StdNetBind`'s recvmmsg / sendmmsg batching and UDP GSO / GRO, its `UDPEgressPool`, and the powerreport IO counters (only libbox / boxdd register a `powerreport.Manager`, libcore does not). Socket protection is unchanged: `ClientBind` dials through the same `DefaultDialer`, whose `DialContext` / `ListenPacket` append `autoDetectBindFunc` just as `UDPListenerControl()` does; network changes reach it the way they reach detour hops (`ResetAllConnections` → `ResetNetwork` → `InterfaceUpdated` → `BindUpdate`). **Verification**: `transport/wireguard/bind_neko_test.go` (fork-added, part of the patch artifact): `TestNekoStdNetBindOnlyWithListenPort` pins the choice; `TestNekoEndpointWithoutListenPortSkipsBatchBuffers` starts 8 endpoints with a `UDPListener` dialer and a fake TUN and bounds the heap growth to 1 MB each (≈ 8 MB each with upstream's line restored). `libcore/box_wireguard_test.go` `TestBoxInstanceWireGuardEndpointsHeap` checks the same through libcore (10 endpoints: +4.7 MB; 244 MB with upstream's line). Emulator, pure-Go libcore test binary, 50 endpoints, 6 rounds: RSS 95 → 128 MB instead of 135 MB → 1.9 GB. The app on the rebuilt AAR (same emulator, 51-member selector including one member reachable through a host WireGuard server, 6 rounds per mode): `:bg` RSS 278 → 288 MB proxy-only and 282 → 292 MB in VPN mode (before: 283 MB → 2.4 GB, start timeout in round 5), the reachable member passed traffic in every round, and a 100 MB download through it ran at 5.5 MB/s both before and after (emulator-bound, so the lost batching is not visible there; real-device throughput not measured). **Upstream**: same selection in v1.14.3 and v1.14.4; not reported upstream (this project reports nothing upstream). On every upgrade re-check the bind selection in `Start` and wireguard-go's `IdealBatchSize`, `MaxSegmentSize` and per-routine preallocation; drop this patch if upstream stops preallocating a full batch per endpoint. Re-checked on 1.14.8: the bind selection and wireguard-go (afd160a056dc) are unchanged; sing-tun 5ecc80f39d21's `UDPEgressPool` change (the member reader now waits for the consumer instead of dropping) only affects `StdNetBind`, which the app's endpoints do not use. |
| WireGuard `ClientBind`: no wait on a failed `Send` (1.14.3-neko-3; back-off part dropped in 1.14.4-neko-1, atomic `conn` part dropped in 1.14.6-neko-1; `client_bind.go` unchanged in 1.14.7) | `transport/wireguard/client_bind.go`; the main path since the patch above (before, only endpoints with `detour` used it). **Why**: on a failed connect, `Send` called `pauseManager.WaitActive()` and `time.Sleep(time.Second)`; `Send` also runs while wireguard-go holds the device state lock (`upLocked` → keepalive → handshake initiation), so every endpoint that cannot connect stalled its start by about a second and blocked `Down()` meanwhile (50 endpoints behind an unreachable detour: `Start` 35 s). The receive back-off made the same two calls, neither returned on `Close()`, while `Down()` / `BindUpdate` wait for the receive routine to exit, so stopping was serialized on those sleeps too. The connect fast path reads `c.conn` without the lock that guards its write: `-race` reports it in `connect` / `receive` / `Send` (pre-existing, on the detour path as well). **What**: `Send` returns the connect error at once (wireguard-go's handshake retries are timer-driven, nothing spins); `conn` is an `atomic.Pointer[wireConn]`. 1.14.3-neko-3 also replaced the receive back-off with a `backoff()` helper that ended on close; 1.14.4 fixed that upstream (cc022098: `WaitActiveContext(c.bindCtx)`, cancelled by `Close()`, then a one-second wait that also ends on `c.done`), so the helper was dropped and upstream's code is used. The same upstream commit only removed `WaitActive` from `Send`, keeping the one-second sleep, and left the plain `conn` pointer, so those two parts stay. 50 endpoints behind an unreachable detour (measured on 1.14.3-neko-3): start 27 ms, close 3 ms. **Verification**: `transport/wireguard/bind_neko_test.go`: `TestNekoClientBindSendFailsFast` (fails with upstream's `Send` restored, re-checked on 1.14.4), `TestNekoClientBindReceiveStopsOnClose` (each active and device-paused; now pins upstream's own back-off) and `TestNekoClientBindConcurrentSendReceiveClose` (meaningful under `-race`, which reports the plain pointer). The package is in `libcore.yml`'s race step. **Upstream**: as above in v1.14.4; not reported upstream. **1.14.5**: upstream made `conn` an `atomic.Pointer` itself, removed `WaitActiveContext` from the receive back-off (6df12745, the back-off now only waits one second or for `done`), and always dials through `ListenPacket` with the peer address as destination instead of `DialContext` for a single peer (fe7d9661, replies from other peer addresses were dropped). `NewClientBind` takes that destination. All eight hunks of the old patch were reported as already applied or reversed; the `Send` part and the `Open` lock below were re-applied by hand and the `conn` part dropped. The fork tests follow the new constructor; the reopen test covers a single-peer and an unspecified destination. On every upgrade re-check `Send` and drop the `Send` part once upstream stops sleeping there. Re-checked on 1.14.8: `client_bind.go` is unchanged. |
| NetworkManager: a platform monitor that never reports an interface is not an error (1.14.8-neko-1) | `route/network.go` `dispatchInterfaceUpdateLocked`: when the default-interface monitor returns nil and implements `NoDefaultInterface() bool` returning true, return without `NetworkPause()` and without logging `missing default interface`. libcore's `interfaceMonitorStub` (the default network is tracked on the Kotlin side) implements it; upstream paused the network and logged that error at ERROR on every start. The `default_interface` (bind interface) branch is untouched: a missing bound interface still pauses and logs. Pinned by libcore `TestBoxInstanceStartDoesNotReportMissingDefaultInterface` (in the `libcore.yml` libcore race step through the `Box(TrafficTracker\|Instance)` pattern); mutation check: `NoDefaultInterface` returning false fails it with the error line. libcore keeps its own pause manager that swallows network pauses (`libcore/pause.go`), so nothing depends on this patch for the WireGuard start deadlock |

### WireGuard `ClientBind` 重开与 Cookie 回复的同步

`transport/wireguard/client_bind.go` 的 `Open` 与 `connect` 共用 `connAccess`，
保证新一轮的 `done` 和 `bindCtx` 一起发布。上游 1.14.7 与 1.14.8 的 `Open` 仍未加锁（该文件两版均未改），补丁照旧。
固定的 wireguard-go `afd160a056dc`（相对 `e4d85ef2ed38` 只改了 `StdNetBind` 的端口选择）
在 `BindUpdate` 中持有 `net` 写锁，关闭旧 bind 并等待接收协程退出；普通数据和
握手发送持有 `net` 读锁。但 `RoutineHandshake` 的 `SendHandshakeCookie`
不持有该锁，且不属于上述等待范围，仍能与重开的 `Open` 并发进入 `connect`。
仅依靠设备的生命周期锁不足以保护这两个字段。

`Close` 仍先取消拨号，再获取 `connAccess`，避免等待锁时无法取消在途拨号。
收发快路径及已有 `conn` 原子指针保持不变。升级时核对 Cookie 回复是否仍绕过
设备网络锁，以及上游 `ClientBind.Open` 是否已与 `connect` 同步。

回归位于 `transport/wireguard/bind_reopen_neko_test.go`，由现有 sing-box race
步骤覆盖：`TestNekoClientBindReopenDuringCookieReply` 通过真实 wireguard-go
握手队列、有效 MAC1 和受控调度触发 Cookie 回复与 `BindUpdate` 交错，移除
`Open` 的锁后 `-race` 报告 `done` / `bindCtx` 竞争；
`TestNekoClientBindReopenResumesTraffic` 覆盖 Dial / Listen 两条路径的旧拨号取消
及连续重开后的本机 UDP 收发。

## Randomized uTLS (1.14.4-neko-4; upstream since 1.14.5)

The randomized fingerprint advertises X25519MLKEM768 and sends its key share in the first ClientHello. In uTLS v1.8.8 the independent draws for those extensions could advertise the group without its share, then fail on a TLS 1.3 HelloRetryRequest for the group. 1.14.4-neko-4 set `CurveIDs_Append_X25519` and `KeyShare_Append_RandomGroups` to 1; upstream 1.14.5 sets the same two weights (39501357, uTLS v1.9.0-alpha.1), so the source patch was dropped in 1.14.6-neko-1. The fork regression `common/tls/utls_randomized_neko_test.go` stays and now pins upstream's weights with deterministic seeds. 1.14.5 also dropped Edge 85 and iOS 14 from the `random` choice (92724ee5), which now picks chrome, firefox or safari. Recheck the weights and the retry path on uTLS upgrades.

## Replayable patch artifact

The whole patch set is materialized as a single replayable diff,
`libcore/patches/sing-box-v1.14.8-neko-1.diff`: a clean clone of upstream tag
v1.14.8 plus this file applied with `patch -p1` reproduces this directory
exactly. Excluded from the artifact (and from the verification comparison):
`.git`, the top-level `clients/` git submodule placeholders (not carried here;
deleted from the upstream clone before diffing — `--exclude=clients` would also
drop `docs/clients/`, which is compared like everything else), and this
`NEKO.md` (a management document, not part of the patches). `check_versions`
also pins the tag to upstream commit `b5576563db0e9cd475f2140d40c269e99dab0085`. Everything else is
in the diff — modified upstream files, new files (`boxapi/`, `nekoutils/`, the
fork's `*_test.go` additions) and the `go.mod`/`go.sum` divergence documented
below. `./run lib check_versions` replays the artifact against a fresh clone
and fails on any drift.

Regenerate the artifact after EVERY change to this directory (from the repo
root):

```bash
TMP=$(mktemp -d)
git clone --depth 1 --branch v1.14.8 https://github.com/SagerNet/sing-box "$TMP/a"
rm -rf "$TMP/a/clients"
cp -R libcore/sing-box "$TMP/b"
(cd "$TMP" && command diff -ruN --exclude=.git --exclude=NEKO.md a b) \
  > libcore/patches/sing-box-v1.14.8-neko-1.diff
```

The `a`/`b` directory names are load-bearing: they keep the diff header paths
deterministic (`patch -p1` strips them). `command diff` bypasses shell aliases
such as `diff --color`, which would leak into the file headers. `diff` exiting 1 just means
"differences found", which is the expected outcome here.

How to upgrade the base: clone upstream SagerNet/sing-box, merge or rebase the
patches onto the new tag, resolve conflicts, replace this directory with the
result (without `.git`), regenerate the patch artifact as above (renamed for
the new tag and patch-set version), and update this file. The 1.13.18 → 1.14.0
rebase extracted the patch set with `diff -ru` against the upstream tag and
re-applied it by hand — see git history. The 1.14.0 → 1.14.1 rebase used the
same `diff -ruN` extraction plus `patch`; only `box.go` (needCacheFile) and
`route/route.go` (NewTracker closure) needed manual conflict resolution. The
1.14.1 → 1.14.2 rebase applied `1.14.1-neko-3` with `patch -p1` without any
reject, offset or fuzz (the only overlapping upstream file, `box.go`, changed
outside the patched hunk); `1.14.2-neko-1` is that set minus the two
`trackersAccess` patches (see the table above). `1.14.2-neko-2` adds the SOCKS5
UDP ASSOCIATE source patch on the same base; the artifact was renamed with it
(`sing-box-v1.14.2-neko-1.diff` → `sing-box-v1.14.2-neko-2.diff`).

The 1.14.2 → 1.14.3 rebase (2026-10-11) applied `1.14.2-neko-2` to a clean
v1.14.3 clone with `patch -p1` without any reject (offsets only, in
`box.go`, `common/dialer/default.go`, `dns/router.go`,
`protocol/group/selector.go` and `protocol/vless/outbound.go`, all of which
upstream also changed; every hunk was checked against the tables above).
The patched `go.mod` / `go.sum` were discarded and the divergence below
re-derived on the upstream files. The vendored tree itself needed no
source change beyond `constant/version.go` (`1.14.3-neko-1`): it builds and
the three fork test files pass unchanged. The API changes landed in libcore
instead: 1.14.3 replaced `adapter.Lifecycle` with
`Start(stage, *adapter.Scope)` (cleanups via `scope.Add`, `Close()` no
longer part of the interface; a691a440) and dropped the managers'
unimplemented `Remove` (a364ff47), so libcore's `platformLocalDNSTransport`
/ `SequentialTransport` and the stubs in `dns_sequential_test.go` take the
scope and lost their no-op `Close` / `Remove`. libcore's `go.mod` follows
the bumped shared modules (and gains `sing-snell` as a new indirect
requirement of the vendored tree). `1.14.3-neko-1` carries exactly the
`1.14.2-neko-2` patch set; the artifact was renamed with it
(`sing-box-v1.14.2-neko-2.diff` → `sing-box-v1.14.3-neko-1.diff`).
`1.14.3-neko-2` adds the WireGuard start-error patch on the same base; the
artifact was renamed with it (`sing-box-v1.14.3-neko-1.diff` →
`sing-box-v1.14.3-neko-2.diff`). `1.14.3-neko-3` adds the two WireGuard bind
patches (`StdNetBind` only for a fixed `listen_port`; `ClientBind` back-off and
`conn`) on the same base; the artifact was renamed with it
(`sing-box-v1.14.3-neko-2.diff` → `sing-box-v1.14.3-neko-3.diff`).

The 1.14.3 → 1.14.4 rebase (2026-10-24) applied `1.14.3-neko-3` to a clean
v1.14.4 clone with `patch -p1`. Two hunks were rejected and re-applied by
hand: in `box.go` (needCacheFile: the neighboring `trafficcontrol.NewManager`
line changed) and two in `transport/wireguard/client_bind.go`, where upstream
fixed the receive back-off itself (cc022098) — the fork's `backoff()` helper
was dropped for upstream's code, the `Send` and atomic `conn` parts kept (see
the table). Every other patched file that upstream also changed
(`common/dialer/default.go`, `dns/router.go`, `option/rule_action.go`,
`route/rule/rule_action.go`, `protocol/group/selector.go`,
`transport/wireguard/endpoint.go`) applied cleanly and was checked against the
tables above; the new ICMP entry point got the `DoNotSelectInterface` check.
The patched `go.mod` / `go.sum` were discarded and the divergence re-derived on
the upstream files (the same five entries). libcore needed no source change:
its `go.mod` follows the bumped shared modules (`quic-go`, `sing`, `sing-quic`,
`sing-tun`, `sing-vmess`, `wireguard-go`), and `go mod tidy` there also moved
`golang.org/x/crypto` to the direct requirements (a libcore test imports it).
The fork tests and the `libcore.yml` race step pass; one mutation check each
for the ICMP guard and the `Send` part. `1.14.4-neko-1` is that set; the
artifact was renamed with it (`sing-box-v1.14.3-neko-3.diff` →
`sing-box-v1.14.4-neko-1.diff`).
`1.14.4-neko-2` changes no source beyond `constant/version.go`: it moves `golang.org/x/net` and
`golang.org/x/crypto` ahead of upstream to their first fixed versions
(2026-10-24, `govulncheck` v1.1.4 on libcore with its build tags and Go
1.26.10 reported seven reachable vulnerabilities, all in these two modules,
which upstream v1.14.4 still pins; the standard library had none), and their
requirements pull `x/term`, `x/text`, `x/mod` and `x/sync` up with them (see
the go.mod section). The artifact was renamed with it
(`sing-box-v1.14.4-neko-1.diff` → `sing-box-v1.14.4-neko-2.diff`).

`1.14.4-neko-3` upgrades `github.com/klauspost/compress` to v1.20.2
(GO-2026-6865) and `github.com/andybalholm/brotli` to v1.2.7
(GO-2026-6888). Both libcore and the vendored sing-box module require at least
Go 1.26.11 for the standard-library fix (GO-2026-6859).

The 1.14.4 → 1.14.6 rebase (2026-11-30) applied `1.14.4-neko-4` to a clean
v1.14.6 clone with `patch -p1 -N --batch`. Rejected and resolved: four hunks in
`common/dialer/default.go` (upstream renamed the interface-selection entry
points, see the dialer row), the uTLS weights in `common/tls/utls_client.go`
(adopted upstream, dropped), and all of `transport/wireguard/client_bind.go`
(upstream adopted the atomic `conn` and rewrote dialing; the `Send` and
`Open` parts were re-applied by hand). Every other patched file that upstream
also changed (`box.go`, `dns/router.go`, `option/rule_action.go`,
`protocol/group/selector.go`, `protocol/socks/outbound.go`,
`protocol/vless/outbound.go`, `route/rule/rule_action.go`,
`route/rule/rule_set_local.go`, `transport/wireguard/endpoint.go`) applied
cleanly and was checked against the tables above. The patched `go.mod` /
`go.sum` were discarded and the divergence re-derived on the upstream files.
libcore's `go.mod` follows the bumped shared modules (among them uTLS
v1.9.0-alpha.1, sing, sing-tun, quic-go, wireguard-go and `x/sys`
v0.49.0). libcore needed two test changes: the REALITY canary follows the new
client (see the REALITY entry), and a missing `neko-sequential` member now
fails in `box.New` (DNS transport dependencies are checked when the manager
initializes) instead of `Start`, with the same message. The fork tests and
the `libcore.yml` race step pass; mutation checks for the five re-applied
dialer / `ClientBind` guards fail their tests. `1.14.6-neko-1` is that set; the
artifact was renamed with it (`sing-box-v1.14.4-neko-4.diff` →
`sing-box-v1.14.6-neko-1.diff`).

The 1.14.6 → 1.14.7 rebase (2026-12-02) applied `1.14.6-neko-1` to a clean
v1.14.7 clone with `patch -p1 -N --batch`. One hunk was rejected: the
`listenSerialInterfacePacket` guard in `common/dialer/default.go`, because
upstream dropped the `interfaceType` / `fallbackInterfaceType` parameters
from the interface-selection entry points (cb61eae7, route options lost
`network_type` / `fallback_network_type`). The guard was re-applied by hand
on the new signature, and the fork test calls `DialParallelNetwork` /
`ListenSerialNetworkPacket` with the new arguments; a mutation check
(guard removed) fails `TestDoNotSelectInterfaceListenPacket`. Every other
patched file that upstream also changed (`dns/router.go`: error logs for
failed non-legacy exchanges; `option/rule_action.go`: `FallbackDelayCompat`;
`route/rule/rule_action.go`; `protocol/group/selector.go`: duplicate-tag
check; `protocol/socks/outbound.go` and `protocol/http/outbound.go`: the handshake timeout is no longer set, restored by the fork in 1.14.7-neko-2, see the table)
applied cleanly and was checked against the tables above. The SOCKS UDP
ASSOCIATE patch stays: in sing fdbcdfd4788f `handshake.go` is unchanged
(`ClientHandshake5` still rewrites a private destination), `client.go` only
drops the handshake timeout, and the fork's `associate` still matches the UDP
branch of `Client.DialContext`.
Other upstream changes checked against the app: `common/tls/utls_client.go`
(ac752224) now filters the ALPS extensions to the protocols in a
user-set ALPN and drops them when none is left, so a uTLS ClientHello with
a custom `alpn` changes shape (only through `utlsALPNWrapper`; the REALITY client builds its own `utls.UClient` and is unaffected); the REALITY fallback above; the TUN
inbound's port-53 hijack under `auto_redirect` was removed (the app does
not use `auto_redirect`). The patched `go.mod` / `go.sum` were discarded and
the divergence re-derived on the upstream files (the same entries as
before). libcore needed no source change: its `go.mod` follows the bumped
shared modules (`quic-go`, `sing`, `sing-mux`, `sing-quic`,
`sing-shadowsocks2`, `sing-shadowtls`, `sing-snell`, `sing-tun`,
`sing-vmess`), and the REALITY canary test follows the moved error text.
`1.14.7-neko-1` is that set; the artifact was renamed with it
(`sing-box-v1.14.6-neko-1.diff` → `sing-box-v1.14.7-neko-1.diff`).
`1.14.7-neko-2` adds the SOCKS / HTTP handshake-deadline patch on the same
base; the artifact was renamed with it (`sing-box-v1.14.7-neko-1.diff` →
`sing-box-v1.14.7-neko-2.diff`).
`1.14.7-neko-3` adds the selector `SelectOutbound` serialization patch on the
same base; the artifact was renamed with it (`sing-box-v1.14.7-neko-2.diff` →
`sing-box-v1.14.7-neko-3.diff`).
`1.14.7-neko-4` adds the legacy-mode fakeip query-type gate on the same base;
the artifact was renamed with it (`sing-box-v1.14.7-neko-3.diff` →
`sing-box-v1.14.7-neko-4.diff`).
On 2026-12-06, before any release shipped `1.14.7-neko-4`, the set gained the
`boxapi` `QueryStats` nil check and Chinese translations of the remaining
English neko comments (`dns/router.go`, `option/rule_action.go`,
`route/rule/rule_action.go`, `dns/router_fallback_test.go`); the version was
kept and the artifact regenerated in place.

The 1.14.7 → 1.14.8 rebase (2026-12-09) applied `1.14.7-neko-4` to a clean
v1.14.8 clone (`b5576563`) with `patch -p1 -N --batch`. No hunk was rejected.
The only patched source file that upstream also changed,
`route/rule/rule_set_local.go` (581e45eb: the file watcher moved into
`RuleSetUpdater`, `NewLocalRuleSet` now stores `path` and `reloadFile` reads
it), took the geo hunk with fuzz 1 (its trailing context line
`reloadFile(filePath)` became `ruleSet.path = filePath` / `reloadFile()`); the
result was read by hand and keeps the geo branches before `path` is set, so the
shared watcher never sees geo rule-sets. A fork test now pins that (see the
nekoutils row). Every other patched file is byte-identical between v1.14.7 and
v1.14.8. The `go.mod` / `go.sum` hunks applied with offsets but were discarded,
and the divergence was re-derived on upstream's files (the same entries).
libcore needed no source change: its `go.mod` follows the bumped shared modules
(`sing`, `sing-quic`, `sing-tun`, `fswatch`, `fsnotify`).
Other upstream changes checked against the app:
- TLS fragmentation after a HelloRetryRequest (b954b356,
  `common/tlsfragment/`): only reached through the route options
  `tls_fragment` / `tls_record_fragment`, which the app never generates (only
  a full custom-config node could set them).
- Local rule-set watcher sharing (581e45eb): the app's only local rule-sets
  are `geoip:` / `geosite:` ones (`generateRuleSet`), which stay unwatched;
  the certificate store and the TLS server now make their watch paths
  absolute (`common/certificate/store.go`, `common/tls/std_server.go`), and
  the app emits neither a certificate store nor a TLS inbound.
- UDP inbound readers yield after a full read batch (66c4fe96,
  `common/listener/listener_udp.go`): affects the app's `direct` inbounds
  (DNS and external-core mappings) by one `runtime.Gosched()` per batch;
  TProxy write-back batching does not apply, the app has no `tproxy` inbound.
- Dependencies (ec4eadbd). sing 46da6330808e: `common/udpnat2` (used by the
  `direct` inbound) bounds each session's queue by bytes (208 KiB, 16 MiB per
  service; was 64 packets), and `common/uot/conn.go` writes the UoT header
  into the packet's front headroom (`ExtendHeader`, declared through
  `FrontHeadroom`) instead of a separate buffer — a caller that hands
  `WritePacket` a buffer without headroom would panic, `Write` / `WriteTo`
  allocate it themselves. The app uses UoT for Shadowsocks and SOCKS nodes;
  a host loopback through this tree (mixed inbound → SOCKS / Shadowsocks
  outbound with `udp_over_tcp`, versions 1 and 2 → server inbound → direct →
  UDP echo; 1 × 64 B, 300 × 1200 B, 50 × 8000 B) echoed every datagram
  without a panic. sing-tun 5ecc80f39d21: the TUN UDP NAT queue is bounded by
  bytes (about 208 KiB per session, 32 MiB in all; drops are logged at warn
  at most once a second), the system / mixed stacks yield after delivering
  UDP, the auto-redirect DNS hijack route fix only applies to Linux
  `auto_redirect` (unused), and the `UDPEgressPool` reader change only
  affects `StdNetBind`. sing-quic 9b628e33ef1b only changes QUIC error
  wrapping (`errors.Is` with `net.ErrClosed` / `io.EOF`; texts unchanged).
  fswatch gains a kqueue backend for Darwin / BSD only.
- Taildrop, the Linux `unshare` crash, OpenConnect and the Apple client
  macro check are outside libcore's build (tags, platform or command).
The fork tests and both `libcore.yml` race steps pass, and
`TestGoldenConfigsInitialize` initializes every golden config with the geo
databases. `1.14.8-neko-1` is the `1.14.7-neko-4` set plus that fork test; the
artifact was renamed with it (`sing-box-v1.14.7-neko-4.diff` →
`sing-box-v1.14.8-neko-1.diff`).
On 2026-12-09, before any release shipped `1.14.8-neko-1`, the maintainer asked
for every dependency to be brought up to date: `go.mod` / `go.sum` were
re-derived as described in the go.mod section below. No source file changed;
the version was kept and the artifact regenerated in place.
The same day the set gained the `route/network.go` patch for platform monitors
that never report a default interface (see the table); the version was kept and
the artifact regenerated in place again.

## go.mod divergence from upstream

`check_versions` requires every module shared with `libcore/go.mod` to sit at
the same version in both files, so dependency bumps land here too.

Since 2026-12-09, by maintainer decision ("update all dependencies", indirect
ones included), every module this go.mod requires sits at its latest release,
with two exceptions:

- every `github.com/sagernet/*` module stays at the version upstream v1.14.8
  pins. Newer versions of these forks belong to other sing-box branches (for
  example `quic-go v0.66.0-sing-box-mod.1`), and the patch set is only checked
  against the combination upstream ships
- `github.com/anthropics/anthropic-sdk-go` stays at upstream's v1.26.0: with
  v1.84.0 `go mod tidy` fails on an ambiguous import
  (`cloud.google.com/go/compute/metadata`, reached through the SDK's tests).
  Only `service/ccm` uses it, which is outside libcore's build

Against upstream v1.14.8's go.mod this gives: the `go` directive at `1.26.12`
(upstream `1.26.0`; 1.26.12 has security fixes to `mime`, `mime/multipart` and
`net/http`), 71 module versions raised, two indirect lines added by the newer
versions (`github.com/kamstrup/intmap`, `github.com/pion/transport/v5`) and
three dropped by `go mod tidy` (`github.com/google/gopacket`,
`github.com/pion/transport/v4`, `golang.org/x/tools`). With the result the
whole module compiles for linux/amd64, android/arm64, windows/amd64 and
darwin/arm64 under `release/DEFAULT_BUILD_TAGS_OTHERS` (plus
`-ldflags=-checklinkname=0`), with the same `go vet` output as before the
upgrade, and the test packages of `adapter`, `common`, `dns`, `option`,
`protocol`, `route`, `transport`, `boxapi`, `nekoutils`, `log`,
`experimental/clashapi` and `experimental/cachefile` give the same per-package
result.

Only 24 of the raised modules are compiled into libcore's Android build (tags
from `libcore/build_tags.sh`): `miekg/dns`, `x/crypto`, `x/sys`, `x/net`,
`x/exp`, `x/mod`, `x/sync`, `x/text`, `x/time`, `ajg/form`,
`andybalholm/brotli`, `anytls/sing-anytls` (v0.0.11 → v0.0.13: writes larger
than 65535 bytes are split into several frames, `Session.Close` sets a
deadline on the connection), `go-chi/chi/v5`, `godbus/dbus/v5`, `huin/goupnp`,
`jackpal/go-nat-pmp`, `jsimonetti/rtnetlink`, `klauspost/compress`,
`koron/go-ssdp`, `libp2p/go-netroute`, `mdlayher/socket`, `go.uber.org/zap`,
`go4.org/netipx` and `lukechampine.com/blake3`. The rest are not linked into
it; most of them serve features libcore does not build (Tailscale, ACME, the
CCM / OCM services, OpenVPN, OpenConnect, Cloudflared, DHCP).

If the "everything latest" policy is ever dropped, these minimums still have
to hold until upstream's go.mod reaches them:

- `go` directive `1.26.11` — minimum patched standard library (GO-2026-6859)
- `github.com/andybalholm/brotli v1.2.7` (upstream v1.1.0) and
  `github.com/klauspost/compress v1.20.2` (upstream v1.19.1) — GO-2026-6888 /
  GO-2026-6865, see neko-3 above
- `github.com/miekg/dns` at the version libcore requires directly
- `golang.org/x/net v0.60.0` (upstream v0.58.0) — security: GO-2026-6603,
  -6610, -6611, -6612 and -6617 (HTTP/2; -6610, malformed framing headers
  accepted by the transport, is the client-side one; the others mainly hit
  HTTP/2 servers, which the app does not run)
- `golang.org/x/crypto v0.56.0` (upstream v0.55.0) — security: GO-2026-6354
  and -6355 (SSH channel deadlock DoS)

To re-derive after a rebase, start from upstream's `go.mod` / `go.sum` and run
in this directory (Go 1.26.x; `jq` needed):

```bash
go mod edit -go=1.26.12   # the current 1.26 patch release
go list -m -u -f '{{if and .Update (not .Replace)}}{{.Path}}@{{.Update.Version}}{{end}}' \
    $(go mod edit -json | jq -r '.Require[].Path') \
  | grep -v -e '^$' -e '^github.com/sagernet/' -e 'anthropics/anthropic-sdk-go' \
  | xargs go get
go mod tidy
```

Then do the same in `libcore/` (`github.com/sagernet/sing-anytls` there is
libcore's own requirement and is raised by hand), check that no
`github.com/sagernet/*` line moved in this file, and re-run
`./run lib check_versions`.

## 2026-11-04 AnyTLS 兼容测试接入

libcore 新增的私有 AnyTLS 兼容出站要求 `github.com/metacubex/utls v1.8.8`，
因此本目录与 libcore 的共同依赖从 v1.8.7 同步到 v1.8.8（`go.mod` / `go.sum`）。
1.14.6-neko-1 随上游升到 v1.9.0-alpha.1，`libcore/anytlscompat` 的测试在该版本下通过。
本次不改 sing-box 协议源码，不改变既有节点选核；私有注册在 libcore/box_include.go。
上游差异包含可选 JLS 代码及 CPU 探测修复；既有调用未设置 JLS，指纹模板文件无变化。
重新生成 `sing-box-v1.14.4-neko-2.diff`，并复核共享 TLS、trial、golden 与补丁 race 测试。
