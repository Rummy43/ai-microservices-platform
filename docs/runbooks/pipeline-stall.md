# Runbook — Pipeline Consumption Stalled / Target Down

**Alerts:** `KafkaConsumerGroupNotProgressing` (page, broker-side) · `PipelineConsumptionStalled` (page) · `TargetDown` (page)
**KafkaConsumerGroupNotProgressing:** broker-side (kafka-exporter) lag on `user-created-topic` > 0 AND the group's committed offset unchanged over 5m, sustained 2m.
**PipelineConsumptionStalled SLI:** producer-vs-consumer counter flow · **threshold:** publishing > 0.05 ev/s for 10m while ALL consumer-side processing counters are flat or absent, sustained 5m. `TargetDown`: `up == 0` for 3m.

## What it means
Events are leaving the outbox but **nothing is arriving on the other side** — the async pipeline is severed end-to-end. This alert exists because the client-side lag metric (`kafka_consumer_fetch_manager_records_lag_max`) decays to `NaN` when the consumer stops fetching (verified by failure injection 2026-07-08: 3,600+ real broker lag, client metric NaN, `KafkaConsumerLagHigh` silent). A consumer that is most broken is least visible to its own metrics — so this rule watches *both sides* of the pipe with absent-safe semantics.

## Measured detection times (live tests 2026-12-10, producer at 1 ev/s, 1m rule evaluation)
| Failure | KafkaConsumerGroupNotProgressing | PipelineConsumptionStalled | TargetDown | KafkaConsumerLagHigh |
|---|---|---|---|---|
| Process stopped | 7m25s (8m23s first run) | 15m25s | 3m25s | silent (series absent) |
| Alive but stuck (hung dependency) | 7m23s | **silent** (see below) | silent (correct) | silent (NaN) |

`PipelineConsumptionStalled` can be fooled: it fires only when consumed rate is exactly zero. A stuck consumer that still completes one record every few minutes keeps it quiet. `KafkaConsumerGroupNotProgressing` asks the broker, so the consumer's own behaviour cannot hide the stall. Treat it as the primary signal.

## Diagnose
```promql
sum(kafka_consumergroup_lag{consumergroup="notification-group",topic="user-created-topic"})                     # broker-side work waiting
sum(delta(kafka_consumergroup_current_offset{consumergroup="notification-group",topic="user-created-topic"}[5m])) # 0 = nothing committed in 5m
up{job="notification-service"}                                   # dead process? (TargetDown should also be firing)
sum(rate(outbox_published_total[10m]))                           # producer side — confirm events are flowing in
sum(rate(notifications_sent_total[10m]))                         # consumer side — confirm the flatline
max(kafka_consumer_fetch_manager_records_lag_max)                # NaN here + real lag at broker = stalled, not slow
```
```bash
# Broker-side truth — the number the client metric can't hide:
docker exec kafka kafka-consumer-groups --bootstrap-server localhost:9092 \
  --describe --group notification-group
```
- `up == 0` → the process is dead; every metric-based alert for it is blind. Restart first, diagnose after.
- `up == 1` but zero processing → listener containers stopped/paused, rebalance wedge, or a hung poll loop: check for `paused` listener logs, rebalance storms, and thread dumps.

## Likely causes → actions
- **Process down** → restart; committed offsets + idempotent consumer make replay safe.
- **Listener containers stopped/paused** (rebalance failure, container error handler gave up) → restart the service; inspect the error that stopped the container.
- **Deserialization poison at the head of every partition** → should route retry→DLT; if the DLT path itself is broken, events wedge — see [dlt-depth](dlt-depth.md).
- **Consumer evicted but still running (zombie)** → logs show `consumer poll timeout has expired` / member leaving group, then sends with no commits. Cause: one poll's processing exceeded `max.poll.interval.ms` (a slow or hung downstream call). The service now refuses to start if `ai.service.read-timeout × max-poll-records` exceeds half the poll interval, and the AI call has a 5 s timeout plus a circuit breaker (`resilience4j_circuitbreaker_state{name="aiEnrichment"}`). If it recurs, find the blocking call in a thread dump.
- **Broker connectivity lost from consumer only** (producer fine) → check network/listener config; consumer logs will show `Connection to node -1` errors.

## Verify recovery
Consumer-side counters (`notifications_sent_total` et al.) advancing again; broker-side group lag trending to 0; `PipelineConsumptionStalled` and `TargetDown` inactive. Recovery reference: the 2026-07-08 injection drained 3,600 records in ~24s once resumed.

## Escalate
Consumer up, counters flat, broker lag growing, and no poison evidence → owner, with a JVM thread dump attached.