# Monitoring requirements: 10-flashcards-quiz

- Language(s): java, python  (primary: Java)
- Framework(s): unknown
- Database(s): sqlite
- Listen port hints: 8010, 8000, 8080
- Scrape path: `/metrics`  ·  expected metric contract: `umb`

## 1. Platform (once per machine)

- [ ] **Docker Engine + Compose v2**: runs Prometheus, Grafana and database exporters (`docker compose version`)
- [ ] **Python 3.9+**: runs monitoring_cli.py (`python --version`)
- [ ] **PyYAML**: reads/writes compose + Prometheus YAML (`pip install -r requirements.txt`)
- [ ] **Free host ports 9090 (Prometheus) and 3000 (Grafana)**: the stack binds both to 127.0.0.1 (`docker compose ps`)
- [ ] **GRAFANA_ADMIN_PASSWORD in .env**: otherwise the default placeholder password is used (`copy .env.example to .env`)

## 2. Application instrumentation

Automatic injection: **MANUAL**: no automatic injector for this stack: copy the generated template from .monitoring/instrumentation/templates/ and expose /metrics.

> Several languages were detected. One project registers ONE scrape target: run `monitoring_cli.py project apply <subfolder> --auto --inject` for every service folder.

| Ecosystem | Package | Required | Install | Why |
|---|---|---|---|---|
| maven/gradle | `org.springframework.boot:spring-boot-starter-actuator` | yes | `added to pom.xml / build.gradle by --inject` | exposes /actuator endpoints |
| maven/gradle | `io.micrometer:micrometer-registry-prometheus` | yes | `added to pom.xml / build.gradle by --inject` | renders Prometheus format |

After injection, **rebuild/restart the application** (`docker compose up -d --build` for containers).

## 3. Databases

No database exporter is bundled for the detected engine(s).
- SQLite is an embedded file database: there is no server process to scrape. Track it through application metrics.

## 4. Prometheus and Grafana (generated automatically by `project apply`)

- File-SD target: `prometheus/targets/10-flashcards-quiz.json` (job `file-sd-native`)
- Alert rules: `prometheus/projects/rules/10-flashcards-quiz.yml`
- Grafana datasource: uid `prometheus` -> `http://prometheus:9090` (provisioned by `grafana/provisioning/datasources/datasource.yml`)
- Dashboard: uid `umb-10-flashcards-quiz` (grafana/provisioning/dashboards/10-flashcards-quiz-umb.dashboard.json)

## 5. Verify

`python monitoring_cli.py project check "<project path>" --traffic 20`
