# Measuring the combat and storage workload on Paper

Use the disposable load probe to compare builds on the same hardware. It runs the
production combat coordinator and a separate temporary SQLite repository in Paper.
Its world adapter models overlapping target sets and emits real Paper particle calls.
It creates no gameplay structures or mobs. The probe is disabled by default and is
packaged separately from the published plugin.

## Reproduce

1. Run `./gradlew clean check loadProbeJar` with Java 25. Copy the core JAR from
   `build/libs/` and the helper from `build/load-probe/` to the empty `plugins/`
   directory of a fresh, disposable Paper 26.3 build 249 server. Leave the core at
   its defaults. Use a separate directory per run. The synthetic journal is created
   during startup and left under the helper's data directory for inspection.
2. After accepting the server terms, use an empty normal world, seed 1701,
   `view-distance=3`, `simulation-distance=3`, `pause-when-empty-seconds=-1`,
   `online-mode=true` and `server-ip=127.0.0.1`. Keep clients disconnected.
3. Start the server in that directory with the following command.

   ```sh
   java -XX:ActiveProcessorCount=4 -Xms1G -Xmx2G \
     -Dinfernolantern.disposableLoadProbe=true -jar paper.jar --nogui
   ```

4. Wait for one `LOAD_RESULT` line and stop normally with `stop`. Reject runs with
   exceptions, missing results or incomplete tower coverage. Record only the
   aggregate line, versions and relevant resource settings. Never distribute
   fixture saves or server logs.

## Workload and interpretation

The fixture tracks 32 synthetic expanded towers in NORMAL mode with a ten-tick
attack interval. All contend for the same 128 deterministic target identities.
Every 20 ticks the fixture removes active targets together through the combat
coordinator and makes their identities available again. This exercises competing
leases, re-selection, row observations and cooling updates. The fixture submits
owner completions once per tick. Its work limits mirror the tested runtime's four
visits per tick, 128 candidates per acquisition and 16 asynchronous requests in
flight. Each accepted beam emits 12 flame calls along a fixed line.

After 100 warm-up ticks, the helper samples 200 consecutive ticks. Triples are
nearest-rank median / p95 / maximum. Paper's tick-end duration includes other
server work. Owner time covers only the fixture dispatch, callbacks and combat
tick. Queue depth samples pending SQLite requests at tick end, excluding the
active writer. Shorter spikes may be missed. See also
[repository measurements](REPOSITORY_AND_JOURNAL.md) for isolated operation costs.

## Example measurement

Paper 26.3 build 249, OpenJDK 25.0.5.1, Linux x86-64, Ryzen 5 3600, four JVM-visible
processors, 2 GiB maximum heap. One disposable boot with the above settings.

| Measurement | Median | p95 | Maximum |
| --- | ---: | ---: | ---: |
| Paper tick (ms) | 0.5214 | 0.7609 | 0.9302 |
| Fixture owner work (ms) | 0.0896 | 0.2614 | 0.4169 |
| Sampled pending requests | 3 | 3 | 4 |

All 32 towers scanned during the sample. The coordinator ran 160 scans, at most
four per tick, and emitted 320 beams with a peak of 48 particle calls per tick.
A separate Gradle verification process was active on the same machine.

This sample excludes mob AI, physical reachability and line-of-sight queries,
real protection callbacks, recipient packet costs and rendering. The candidate
lists are precomputed. A server under player load needs independent measurements
of those costs, competing world events, recovery backlog and mobile transactions
before G4 acceptance. These numbers establish no supported tower-count limit.
