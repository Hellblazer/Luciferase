# Docker Deployment

**Purpose**: Files for a two-node Docker Compose stack with Prometheus, Grafana and Jaeger

**Last Updated**: 2026-12-16
**Status**: Not working end to end. The files describe a deployment that the code does not yet implement. See "Known gaps" before running anything.

---

## Files

| File | Role |
|------|------|
| `Dockerfile` | Two-stage build (Temurin 24 JDK, then JRE). Starts `java` with `-D` properties built from environment variables |
| `docker-compose.yml` | Services `node1`, `node2`, `prometheus`, `grafana`, `jaeger`; network `luciferase-net` |
| `config/application.properties` | Settings file mounted at `/config`. No code in `simulation/src/main` reads it |
| `prometheus.yml`, `grafana-datasources.yml` | Scrape and datasource configuration |
| `grafana-dashboards/` | Dashboard JSON directory. Contains only a README; no dashboard JSON is committed |

Ports as written in `docker-compose.yml`: node 1 health on host 8081, metrics on 9091; node 2 on 8082 and 9092; Prometheus 9090; Grafana 3000; Jaeger 16686.

---

## Known gaps

Checked against the tree on 2026-12-16:

1. **Dockerfile build stage fails.** It copies `von`, `e2e-test`, `gpu-test-framework` and `resource` from the repository root. `von` is a package inside `simulation`, and `e2e-test` does not exist. `gpu-test-framework` and `resource` are external dependencies, not root directories. `docker build` stops at the first missing `COPY` source.
2. **Java version mismatch.** The Dockerfile uses Temurin 24. The project targets Java 25 (`java.target.version` in the root `pom.xml`).
3. **The image has no entry point jar.** `simulation/pom.xml` sets no `mainClass`, so `java -jar /app/app.jar` has no `Main-Class` to run.
4. **Environment variables are not read.** The container passes `-Dnode.name`, `-Dnode.port`, `-Dpeer.host`, `-Dpeer.port`, `-Dtls.*` and `-Dlog.level`. No class in `simulation/src/main` reads any of these properties or the matching environment variables (`NODE_NAME`, `MY_PORT`, `PEER_HOST`, `PEER_PORT`, `TLS_ENABLED`, `CERT_PATH`, `KEY_PATH`, `CA_CERT_PATH`).
5. **No `/health` endpoint on port 8080.** The healthcheck in `docker-compose.yml` calls `http://localhost:8080/health`. The simulation's viz servers expose `/api/health` on their own ports, not `/health`.
6. **No Prometheus endpoint.** `prometheus.yml` scrapes `node1:9090` and `node2:9090`. The simulation has no Prometheus exporter. Metrics are in-process (`ObservabilityMetrics`, `TopologyMetrics`) or served as JSON by the viz servers at `/api/metrics`.
7. **Metric names do not exist.** The `luciferase_*` names in the Grafana and Prometheus examples are not emitted by the code.
8. **Scaling command is wrong.** `docker-compose up -d --scale node=3` refers to a service named `node`. The services are `node1` and `node2`, and each has fixed ports and a fixed `NODE_NAME`, so scaling does not apply.
9. **Image metadata.** The Dockerfile `LABEL maintainer` line contains a personal email address. Review before publishing the image.

Fixing these is a code and configuration task, not a documentation task.

---

## What the stack is meant to do

Two nodes each own one half of the x range (node 1 0-50, node 2 50-100), exchange entities over gRPC, and report health and metrics. The TwoNode example in `../distributed/README.md` is the working version of the two-node exchange, run as local JVM processes rather than containers.

---

## Running it (once the gaps are closed)

```bash
# From the repository root (the build context must contain all modules)
mvn clean install -DskipTests
docker build -t luciferase:latest -f simulation/examples/docker/Dockerfile .

cd simulation/examples/docker
docker-compose up -d
docker-compose ps
docker-compose logs -f node1 node2
docker-compose down        # add -v to remove volumes
```

TLS is off by default (`TLS_ENABLED=false`). Certificate generation is described in `../DEPLOYMENT_GUIDE.md`. Until the environment variables are read, setting `TLS_ENABLED=true` has no effect.

---

## Resource settings in the compose file

Each node has a 2 GB heap (`-Xms2g -Xmx2g` in `JAVA_OPTS`) and a Docker memory limit of 4 GB with a 2 GB reservation. These are configuration values, not measurements.

---

## Support

Issues: https://github.com/Hellblazer/Luciferase/issues
