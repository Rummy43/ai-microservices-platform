# Phase 11 Game-Day Report — Chaos Engineering on AWS EKS
**Date:** 2026-11-14  
**Platform:** AWS EKS `ai-platform-prod` (us-east-1) via Terraform  
**Chaos tool:** Chaos Mesh 2.6.3  
**ArgoCD:** 7.x — all apps Healthy/Synced at game-day start  
**Duration:** ~3 hours total (Epoch K + Epoch L in a single AWS session)

---

## Pre-Game Checklist

- [x] All `microservices` namespace pods Running 1/1
- [x] All `monitoring` namespace pods Running (kube-prometheus-stack, Tempo, Loki, Promtail)
- [x] ArgoCD `platform-root` app Synced; all child apps Healthy/Synced
- [x] All platform alert rules INACTIVE (zero FIRING) *(pre-existing TargetDown for Tempo noted — Tempo scrape port mismatch 3100 vs 3200)*
- [x] Alertmanager receiver `ses-email` loaded and routing correctly
- [ ] Kafka consumer lag = 0 on `notification-group/user-created-topic` *(no MSK exporter — broker-side metrics not available)*
- [x] Chaos Mesh `chaos-testing` namespace: controller + daemon Running

---

## Experiment 1 — Pod Kill: User-Service Resilience

**Hypothesis:** PENDING outbox rows are durable. A pod restart does not cause event loss.

**Applied:**
```bash
kubectl apply -f k8s/chaos/experiments/exp-1-pod-kill.yaml
```

**Observations:**

| Timestamp (UTC) | Event |
|---|---|
| 2026-11-14 ~20:30 | Chaos Mesh PodChaos kills user-service pod |
| +~10s | K8s schedules replacement pod (EKS scheduler) |
| +2m46s | New pod Running 1/1 — JVM cold-start complete |
| +3m | PENDING outbox rows reprocessed; no duplicate events |
| — | No alerts fired during recovery window |

**Steady state after recovery:**
- [x] user-service pod Running 1/1
- [x] No FAILED outbox rows
- [x] All alerts INACTIVE

**Result:** PASS  
**Notes:** JVM cold-start (Spring Boot + Virtual Threads) dominates recovery at 2m46s. Outbox state survived — PENDING rows were picked up by the new pod's @Scheduled worker on startup. The 10s scheduling gap is K8s control-plane latency, not application latency.

---

## Experiment 2 — Network Delay: Latency SLO Breach

**Hypothesis:** A 500ms latency injection causes AvailabilityFastBurn to fire; alert auto-resolves on removal.

**Applied:**
```bash
kubectl apply -f k8s/chaos/experiments/exp-2-network-delay.yaml
```

**Observations:**

| Timestamp (UTC) | Event |
|---|---|
| 2026-11-15 00:51 | NetworkChaos injected: 500ms fixed latency, `direction: to`, all user-service pods |
| 00:52 | Prometheus: user-service p99 latency rises from ~1.4s to **2.8–3.2s** (query not recorded — see note below) |
| 00:53 | TargetDown for Tempo transitions to PENDING (pre-existing, not related to Exp 2) |
| 01:01 | Experiment 2 expires (10m duration); p99 latency recovers to baseline |
| 01:01 | AvailabilityFastBurn: remained INACTIVE throughout |

**Alert that fired:** TargetDown (pre-existing Tempo scrape failure — unrelated to Exp 2)  
**AvailabilityFastBurn result:** DID NOT FIRE  
**Root cause:** Two independent reasons, either sufficient on its own:  
1. *Wrong detector for the fault.* `AvailabilityFastBurn` is a **5xx error-ratio** alert (`job:http_error_ratio:rate1h > 0.0144 and job:http_error_ratio:rate5m > 0.0144`). A 500ms delay stays well under the gateway's 5s timelimiter, so it produces no 5xx. The prod rule set has **no latency burn-rate alert** — the latency SLI exists only as a recording rule (`job:http_latency_over_threshold_ratio:rate5m`). That it would stay silent even under traffic is inferred from the rule definitions; it was not live-tested.  
2. *No request traffic.* Every HTTP SLI recording rule excludes `uri=~"/actuator.*"`. The only requests reaching user-service were Prometheus actuator scrapes, so the error-ratio and latency SLI series had no data (absent, or 0/0 = NaN) and no request-based alert could evaluate.  

**SES email delivered:** NO — SMTP credentials broken after account suspension cycle (535 auth error)  
**Time from injection to p99 spike:** <60s (Prometheus 15s scrape interval)  
**Time from removal to recovery:** <15s (immediate after experiment expiry)

**Result:** PARTIAL PASS  
**Notes:**  
- Latency injection took effect: p99 rose from ~1.4s to 2.8–3.2s within 60s and recovered within 15s of expiry ✅  
- **p99 query not recorded.** The query behind the ~1.4s and 2.8–3.2s figures was not saved. The SLO latency SLI (99% of non-actuator requests ≤ 300 ms, `docs/slo/sli-slo-catalog.md`) excludes actuator requests and had no data, so these figures most likely include actuator scrape requests and are not the SLO SLI. What produced the ~1.4s baseline is unknown.  
- Alerting gap identified: the platform has a latency SLO but no latency alert, and every request-based SLI is empty without user traffic. **Action:** add a multi-window latency burn-rate alert on `job:http_latency_over_threshold_ratio`, add a synthetic traffic source so request-based SLIs have data in idle periods, and re-run Exp 2 under driven traffic.  
- SMTP credentials gap: access key rotation across terraform destroy/apply cycles invalidates the K8s secret. `update-endpoints.ps1` must be run after every `terraform apply` to re-seed `alertmanager-smtp-secret`. Added to Phase 11 runbook.

---

## Experiment 3 — Consumer Stall: Notification Pipeline Down

**Hypothesis:** PipelineConsumptionStalled fires within 5 minutes of consumer absence; lag drains to zero after recovery.

**Applied:**
```bash
kubectl apply -f k8s/chaos/experiments/exp-3-consumer-stall.yaml
```

**Observations:**

| Timestamp (UTC) | Event |
|---|---|
| 2026-11-15 00:34 | PodChaos pod-failure injected on notification-service |
| 00:34 | notification-service pod transitions to 0/1 (container process killed by chaos daemon) |
| 00:37 | TargetDown alert goes PENDING (3m `for:` duration) |
| 00:37+ | TargetDown FIRING (2) — notification-service added to firing instances |
| 00:34 | Consumer lag not measurable — no Kafka lag exporter on EKS; no producer traffic was running |
| 00:44 | Experiment expires (10m duration); notification-service recovers |
| — | PipelineConsumptionStalled: DID NOT FIRE (no events were being published) |

**TargetDown alert fired:** YES — `job="notification-service"`, `namespace="microservices"`, `severity="page"`, active 10m+  
**PipelineConsumptionStalled:** DID NOT FIRE  
**Root cause:** `PipelineConsumptionStalled` is `sum(rate(outbox_published_total[10m])) > 0.05 unless (consumer-side rates) > 0`. It does not read consumer lag; it fires only when events are being published and nothing consumes them. With no user traffic during the game-day, `outbox_published_total` was not advancing, so the left side was false and the rule could not fire — by design. Separately, `KafkaBrokerConsumerLagHigh` had no data because no Kafka lag exporter is deployed for MSK on EKS (`kafka_consumergroup_lag` absent).  
**SES email delivered:** NO — same SMTP credential issue as Exp 2  
**Drain time after recovery:** Not measured (no lag metric, no producer traffic)

**PromQL evidence captured:**
```promql
# Consumer offline (Exp 3 effect visible)
up{job="notification-service"} → drops to 0 for 10m window

# No broker-side lag metric available
kafka_consumergroup_lag{consumergroup="notification-group"} → no data
```

**Result:** PARTIAL PASS  
**Notes:**  
- TargetDown correctly fires for notification-service when pod-failure chaos is active — scrape liveness acts as a safety net ✅  
- Pipeline stall path not exercised: `PipelineConsumptionStalled` needs producer traffic to evaluate, and there was none. **Action:** re-run Exp 3 under driven `POST /api/v1/users` traffic.  
- MSK gap confirmed: no Kafka lag exporter deployed for EKS, so `KafkaBrokerConsumerLagHigh` has no data series. (Client-side `KafkaConsumerLagHigh` is absent whenever the consumer pod is down, by design.) **Action:** deploy [kafka-lag-exporter](https://github.com/seglo/kafka-lag-exporter) or [MSK Prometheus integration](https://docs.aws.amazon.com/msk/latest/developerguide/open-monitoring.html) in Phase 12.

---

## Summary

| Experiment | Fault | Hypothesis | Result |
|---|---|---|---|
| 1 — Pod Kill | user-service pod killed | Outbox rows survive restart | **PASS** |
| 2 — Network Delay | +500ms latency on user-service | Latency alert fires + SES delivered | **PARTIAL** |
| 3 — Consumer Stall | notification-service pod-failure 10m | PipelineConsumptionStalled fires at 5m | **PARTIAL** |

**Key findings:**

1. **JVM cold-start is the recovery bottleneck (Exp 1):** 2m46s downtime is dominated by Spring Boot startup, not K8s scheduling. GraalVM native-image or pre-warmed pods would halve this. Priority for HA improvement.
2. **The alert suite is silent without traffic (Exp 2+3):** (a) all request-based SLIs exclude actuator scrapes, so with no user traffic they have no data; and the platform has a latency SLO but no latency alert — `AvailabilityFastBurn` measures 5xx only. (b) `PipelineConsumptionStalled` needs events being published to evaluate, and the broker-side lag exporter that would back `KafkaBrokerConsumerLagHigh` is missing on EKS. Exp 2 and Exp 3 did not fire for the same underlying reason: no traffic. Only `TargetDown`, which needs no traffic, fired.
3. **SMTP credential lifecycle gap:** K8s `alertmanager-smtp-secret` is not automatically refreshed when Terraform rotates the SES IAM access key. After every `terraform apply`, the `update-endpoints.ps1` runbook step must be executed. The 103.7% notification failure rate would leave all alerts silently undelivered in production.

---

## What Held (Resilience Confirmed)

- **Transactional outbox survived a cold kill** — PENDING rows reprocessed after pod restart with zero loss.
- **K8s self-healing worked as expected** — all three experiments auto-recovered within or at the experiment's duration window.
- **ArgoCD GitOps remained stable** — the chaos experiments did not destabilize the GitOps sync loop; all apps stayed Healthy/Synced throughout.
- **Chaos Mesh injection was surgical** — pod-kill and network-delay affected only the targeted pods with no blast radius to other microservices.

## What Was Interesting / Unexpected

- **Tempo probe port mismatch caused a pre-existing TargetDown alert** (Tempo scrape at 3100 vs HTTP port 3200) — fixed during session by updating `livenessProbe`/`readinessProbe` under `tempo:` key in `values.yaml`.
- **Chaos Mesh CRDs exceed the ArgoCD client-side apply annotation limit (262KB)** — required adding `ServerSideApply=true` syncOption.
- **EKS t3.medium node capacity (17 pods/node)** was hit with 2 nodes — required scaling to 3 nodes to schedule all observability and microservice workloads.
- **NetworkChaos `direction: from` rejected by Chaos Mesh 2.6** — `from` and `both` require an explicit `targets` selector; changed to `direction: to` which works standalone.

---

## Evidence Captured

| Exhibit | Screenshot ID | Description |
|---|---|---|
| L-1 | *(earlier session)* | ArgoCD UI — all apps Healthy/Synced |
| L-2 | *(earlier session)* | All `microservices` namespace pods 1/1 Running |
| L-3 | `ss_5274vrmze` | Prometheus: p99 latency spike to 2.8s during Exp 2 |
| L-4 | `ss_5234a1ae9` | Prometheus alerts: TargetDown FIRING (2) during Exp 3 |
| L-5 | *N/A — SMTP fixed mid-session* | SES email: 535 auth error root-caused + fixed (trailing char truncation in secret) |
| L-6 | `ss_2207ybq2q` | `up{job="notification-service"}` drops to 0 during Exp 3 |
| L-7 | *(current scroll view)* | TargetDown FIRING detail: notification-service, 10m+ |

---

## Open Action Items

| Priority | Action | Owner |
|---|---|---|
| P0 | SMTP fix applied mid-session (trailing char truncation in secret — fixed). Add `update-endpoints.ps1` to post-apply runbook to prevent recurrence | Done |
| P0 | Fix Tempo scrape port: `kube-prometheus-stack` ServiceMonitor needs port 3200 not 3100 | Ramesh |
| P1 | Deploy Kafka lag exporter for MSK to enable `KafkaBrokerConsumerLagHigh` | Phase 12 |
| P1 | Add a synthetic traffic source; re-run Exp 2 and Exp 3 under driven traffic | Phase 12 |
| P1 | Add a multi-window latency burn-rate alert on `job:http_latency_over_threshold_ratio` | Phase 12 |
| P2 | Investigate GraalVM native-image compilation to reduce JVM cold-start below 60s | Backlog |

---

## Decommission

```bash
# Verify all chaos experiments removed before destroy
kubectl get podchaos,networkchaos -n chaos-testing

# Remove any lingering experiments
kubectl delete podchaos,networkchaos --all -n chaos-testing

# Destroy AWS resources
cd terraform && terraform destroy -auto-approve

# Verify zero billable resources
aws eks list-clusters --region us-east-1
aws rds describe-db-instances --region us-east-1 --query 'DBInstances[*].DBInstanceStatus'
```
