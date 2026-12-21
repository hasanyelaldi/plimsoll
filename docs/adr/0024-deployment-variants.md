# 0024 Deployment variants

- Status: accepted
- Date: 2026-12-20
- Issue: #49
- Amends: ADR 0017 (Istio data plane mode)

## Context and problem statement

`ProjectCollector` takes every Istio manifest under the analysed directory. Without data plane labels (ADR 0017) it
assumes every caller has a sidecar, so every edge gets an Istio layer, and a callee without a VirtualService gets
Istio's default retry policy.

Some repositories deploy their services in several ways. TrainTicket's
`deployment/kubernetes-manifests/k8s-with-istio` (May 2021) deploys the older architecture, without
`ts-gateway-service`, together with an Istio ingress `Gateway`. The current gateway (August 2022) is deployed only by
`quickstart-k8s`, which has no Istio manifest. The gateway's 39 edges got the Istio default (3 tries), and 34 A3
findings came from a combination the repository never deploys.

## Decision

- A **deployment variant** is a directory that directly holds Kubernetes workload manifests (`Deployment`,
  `StatefulSet`, `DaemonSet`). It deploys a service of the graph when one of its workloads has the service's name as
  `metadata.name` or as an `app` / `app.kubernetes.io/name` label on the workload or its pod template.
- A `.yaml.sample` / `.yml.sample` file that looks like a Kubernetes manifest counts as a workload manifest of its
  directory, for variants only (never as an Istio manifest or for data plane labels). TrainTicket's `quickstart-k8s`
  deploys from `yamls/deploy.yaml.sample`, which `hack/deploy` turns into the `deploy.yaml` it applies.
- A variant **comes with Istio** when an Istio manifest is in its directory or in a directory above it (the analysed
  directory included).
- When at least one variant comes with Istio, a service whose workloads are all in variants without Istio is
  deployed only outside the mesh. Its edges get no Istio layer, with a note naming its workloads and the variants that
  come with Istio. Only the caller decides, as in ADR 0017: the proxy that applies a VirtualService or the default
  retry policy is the caller's.
- A service no workload manifest deploys is assumed to be in the mesh, as before.
- When no variant comes with Istio (the Istio manifests sit apart from every workload, for example `istio/` next to
  `k8s/`), the manifests do not say which deployment they belong to, and nothing changes.
- With data plane labels read, ADR 0017 decides and variants are not read. An Envoy dump given with `--effective`
  still replaces the declared layers of its caller (ADR 0016).
- A note per variant lists how many services of the graph it deploys and whether it comes with Istio. The workload
  manifests are listed under the manifests read in Coverage when they kept a service out of the mesh.

## Considered options

- **Note only.** Keep the Istio layer and list the variants. Rejected: the findings stay wrong; the note is easy to
  miss next to 34 A3 findings.
- **`--manifests <dir>`.** Let the user pick one manifest directory. Rejected for now: it needs knowledge of the
  repository, and a directory analysed without it would still mix variants. It can come later on top of this.
- **Drop the Istio layer for a service no variant with Istio deploys** (chosen). It uses only what the manifests
  show, and changes nothing when they do not tell variants apart.

## Consequences

- On TrainTicket `ts-gateway-service` and `ts-food-delivery-service` (both deployed only by `quickstart-k8s`) lose
  their Istio layer: the 34 A3 `INFO` findings on the gateway's routes go, and A1 errors go from 17 to 12.
- A variant is a directory: manifests of one deployment spread over sibling directories (for example `base/` and
  `istio/` of a Kustomize layout) count as separate variants. Kustomize, Helm templates and labels set only in the
  cluster are not read.
