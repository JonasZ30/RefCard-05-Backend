# RefCard05 — Backend: CI/CD, RDS, S3/IAM, ECS-Deployment

Dieses Dokument beschreibt das Vorgehen und die Nachweise für den **Backend-Teil**
von RefCard05 (Spring Boot). Frontend (React + Vite, EC2/ECS) wird separat im
Repo `RefCard-05-Frontend` dokumentiert (`docs/CICD-Frontend-Dokumentation.md`).

Repo: https://github.com/JonasZ30/RefCard-05-Backend
AWS-Account (Learner Lab): `851725257815`, Region `us-east-1`

Alles in diesem Dokument ist **live gegen die echte AWS-Umgebung verifiziert**
(CLI-Belege unten), nicht nur Code-seitig behauptet.

## 1. Architektur

```
GitHub Push (main / Tag v*.*.*)
  └─ test → build → deploy (EC2, rsync)
                   └─ docker (Docker Hub)
                        └─ deploy-ecs (ECR → ECS Fargate hinter bestehendem ALB)
```

Die Pipeline bündelt alle drei Übungen (EX-01/02/03) wie im Frontend-Repo:
jeder Push deployt auf EC2 **und** pusht nach Docker Hub **und** aktualisiert
den ECS-Service.

## 2. CI/CD-Pipeline (`.github/workflows/deploy.yml`)

5 Jobs: `test` → `build` → `deploy` → `docker` → `deploy-ecs`.

| Job | Zweck |
|---|---|
| `test` | `./mvnw test` gegen die eingebettete H2-Datenbank |
| `build` | `./mvnw clean package -DskipTests`, Jar als Artefakt hochgeladen |
| `deploy` | Jar per `rsync` über SSH auf die bestehende EC2-Instanz, systemd-Service neu gestartet (EX-01) |
| `docker` | Multi-Stage-`Dockerfile`-Build, Push nach Docker Hub (`jonas30/biztrips-backend`, EX-02) |
| `deploy-ecs` | Image zusätzlich nach ECR gepusht, `task-definition.json` gerendert, bestehender ECS-Service aktualisiert (EX-03) |

**EC2-Ziel:** dieselbe Instanz, die bereits im Vorgänger-Repo
[`RefCard-03-04-Backend`](https://github.com/JonasZ30/RefCard-03-04-Backend)
für EX-01 eingerichtet wurde (systemd-Service `businesstrips.service`, MariaDB
nativ installiert) — nicht neu angelegt (`i-078b69e2f2d8ed5f0`).

> **Stolperstein, real aufgetreten:** AWS-Academy-Learner-Lab-Instanzen bekommen
> bei jedem Lab-Neustart eine **neue öffentliche IP**. Das `EC2_HOST`-Secret
> muss deshalb bei jeder neuen Session nicht nur mit frischen AWS-Keys, sondern
> auch mit der aktuellen `aws ec2 describe-instances`-IP aktualisiert werden —
> sonst scheitert der `deploy`-Job beim SSH-Verbindungsaufbau.

### Caching (Stufe 3, Kriterium „eigene CI/CD-Pipeline")
- `actions/setup-java` mit `cache: maven` in `test` und `build`.
- `docker/build-push-action` mit `cache-from/cache-to: type=gha` in `docker` und `deploy-ecs`.

### Versionierung (Kriterium „Strukturierte Versionierung", konsistent zum Frontend)
`docker/metadata-action` erzeugt die Tags zur Build-Zeit:

| Tag-Typ | Beispiel | Wann vorhanden |
|---|---|---|
| `prod01` / `latest` | fest | immer |
| `type=sha,format=long` | `sha-82322e09…` | immer, 1:1 Commit-Referenz |
| `type=semver` | `1.0.0`, `1.0` | nur bei Push eines Git-Tags `vX.Y.Z` |

Release geschnitten: `v1.0.0` (lokal getaggt, Push löst Pipeline erneut aus
und taggt Docker-Hub- **und** ECR-Image zusätzlich mit `1.0.0`/`1.0`).

**Nachweis — ECR-Repository, echte Images mit SHA-Tag:**
```
$ aws ecr describe-images --repository-name biztrips --query "sort_by(imageDetails,&imagePushedAt)[-1:].imageTags"
["latest", "sha-82322e090e2bd7f6e7259ce49810e8e69f4a2675"]
```

**Nachweis — Commit-Verlauf, jede Übung/Aufgabe einzeln erkennbar:**
```
82322e0 fix: DB-Passwort per GitHub Secret injizieren statt Secrets Manager (SCP-Sperre im Lab)
1f8254a feat: RDS-Pooling fixen und S3-Storage hinzufügen
b6e4858 feat: EX-03 Deployment auf AWS ECS mit RDS
fdf64f1 feat: EX-02 Docker image for Docker Hub
653f6f4 fix: Pipeline issue EX-01
457af24 feat: EX-01 Deploy AWS EC2
5f4e5d4 chore: First commit
```

## 3. Backend an RDS/MariaDB — Konfiguration über Secrets (Aufgabe 2)

**Keine Zugangsdaten im Code.** `application.properties` enthält keine
`spring.datasource.*`-Werte; sie kommen ausschliesslich aus Umgebungsvariablen:

```
SPRING_DATASOURCE_URL=jdbc:mariadb://biztrips-backend-db.czuya0qm2wp6.us-east-1.rds.amazonaws.com:3306/db_biztrips
SPRING_DATASOURCE_USERNAME=admin
SPRING_DATASOURCE_PASSWORD=<siehe Abschnitt "Secrets-Manager-Sperre" unten>
```

### Schema-Fix (Lücke aus dem Frontend-Compose-Test)

Vorher: `spring.jpa.hibernate.ddl-auto=update` stand nur im `mariadb`-Profil.
Startete die App stattdessen — wie in ECS und im Frontend-`docker-compose.yml`
— nur über `SPRING_DATASOURCE_*`-Env-Variablen **ohne** `SPRING_PROFILES_ACTIVE=mariadb`,
blieb Hibernates Default (`none`) aktiv: eine frische MariaDB bekam nie ein Schema.

**Fix:** `spring.jpa.hibernate.ddl-auto=update` liegt jetzt in der
profil-unabhängigen `application.properties`, gilt für H2, `mariadb`-Profil
**und** den reinen Env-Var-Fall gleichermassen.

**Nachweis — vollständiger Fullstack-Compose-Test mit frischer DB (frisches
Volume, kein Alt-Schema):**
```
$ cd RefCard-05-Frontend/compose && docker compose up -d db
$ docker compose up -d backend    # SPRING_PROFILES_ACTIVE nicht gesetzt
$ curl http://localhost:8080/actuator/health
{"status":"UP", "components":{"db":{"status":"UP", ...}}}
$ curl http://localhost:8080/v1/trips
[{"id":1,"title":"BT01", ...}, ...]            # Demo-Daten korrekt geseedet
$ docker compose up -d frontend
$ curl -I http://localhost:8081/               # HTTP/1.1 200
```
DB → Backend → Frontend laufen zusammen, ohne manuelle Schema-Erstellung.

### Stolperstein: RDS-Connection-Limit (real aufgetreten, live gelöst)

`db.t3.micro` hat `max_connections ≈ 42`. Während eines Rolling-Deployments
laufen kurzzeitig alte + neue ECS-Tasks parallel, zusätzlich hängt die
EC2-Instanz (EX-01) dauerhaft an derselben RDS — mit HikariCPs Standard-Pool
von 10 Verbindungen je Instanz kippte das die Grenze:

```
WARN ... Error: 1040-08004: Too many connections
ERROR ... Unable to determine Dialect without JDBC metadata
```

Die Tasks crashten beim Start, ECS versuchte es erneut, crashte wieder —
über mehrere Tage akkumulierten sich **>350 nicht sauber geschlossene
("Zombie")-Verbindungen**, weil abrupt beendete JVMs ihren Hikari-Pool nicht
mehr schliessen konnten und MariaDBs `wait_timeout` (Default: Stunden) die
Altlast erst viel später aufgeräumt hätte.

**Fix (zwei Teile):**
1. `spring.datasource.hikari.maximum-pool-size=5` (statt Hikari-Default 10) —
   EC2 + alte/neue ECS-Tasks bleiben selbst mitten im Rollout unter dem Limit.
2. Einmaliger `aws rds reboot-db-instance`, um die bereits angesammelten
   Zombie-Verbindungen sofort zu kappen (kein Fix fürs nächste Mal nötig, der
   Pool-Size-Fix verhindert die Neubildung).

**Nachweis — stabiler Rollout danach:**
```
$ aws ecs describe-services --cluster biztrips-cluster --services biztrips-service \
    --query "services[0].{status:status,desired:desiredCount,running:runningCount}"
{ "status": "ACTIVE", "desired": 2, "running": 2 }
```

### Stolperstein: Secrets Manager per SCP gesperrt (real aufgetreten)

Ursprünglich lag `SPRING_DATASOURCE_PASSWORD` wie in
`docs/exercises/EX-03-deploy-AWS-ECS.md` über `secrets`/AWS Secrets Manager in
`task-definition.json`. Beim Task-Start schlug das fehl:

```
AccessDeniedException: ... secretsmanager:GetSecretValue ...
with an explicit deny in a service control policy
```

AWS Academy hat eine **Service-Control-Policy**, die `secretsmanager:GetSecretValue`
für die vom ECS-Task übernommene `LabRole`-Session explizit verbietet — unabhängig
von IAM-Rechten, nicht umgehbar (bestätigt auch bei `iam:PutRolePolicy`, siehe
Abschnitt 4). Das ist eine Lab-Sandbox-Einschränkung, kein Code-Fehler.

**Fix:** Das RDS-Passwort wurde neu generiert und liegt als GitHub-Secret
`DB_PASSWORD` im Repo. Ein zusätzlicher Workflow-Schritt (`jq`) injiziert es
**zur Deploy-Zeit** in die bereits von `amazon-ecs-render-task-definition`
gerenderte Datei — das Passwort steht nie im Klartext im Git-Repo (das Repo ist
public, das war hier nicht verhandelbar):

```yaml
- name: DB-Passwort aus GitHub Secret injizieren
  run: |
    TASK_DEF_FILE="${{ steps.render-task-def.outputs.task-definition }}"
    jq --arg pw "${{ secrets.DB_PASSWORD }}" \
      '.containerDefinitions[0].environment += [{"name":"SPRING_DATASOURCE_PASSWORD","value":$pw}]' \
      "$TASK_DEF_FILE" > "$TASK_DEF_FILE.tmp"
    mv "$TASK_DEF_FILE.tmp" "$TASK_DEF_FILE"
```

Das erfüllt weiterhin „Konfiguration über Secrets" (GitHub Secret statt AWS
Secrets Manager) — in einem produktiven Account ohne diese SCP wäre der
ursprüngliche Secrets-Manager-Weg der sauberere.

### Konfiguration zusätzlich sauber getrennt (Stufe 3)
- **Default-Profil**: H2, embedded, für Tests/schnellen lokalen Start.
- **`mariadb`-Profil**: lokale MariaDB via `docker/docker-compose.yml`.
- **Produktion (ECS)**: kein Profil nötig, reine Env-Var-/GitHub-Secret-Konfiguration.

## 4. Backend-Anbindung an S3 + IAM Least-Privilege (Aufgabe 2)

RefCard04 (lokaler/Volume-Bilder-Storage) wurde in der Historie dieses Repos nie
umgesetzt — der S3-Storage für RefCard05 wurde deshalb hier neu gebaut.

### Code
- `software.amazon.awssdk:s3` (+ BOM) in `pom.xml`.
- `ch.bbw.trips.storage.S3Config` — `S3Client`/`S3Presigner`-Beans.
- `ch.bbw.trips.storage.ImageController` — `/v1/images`:
  - `POST /v1/images` (multipart) → Upload nach S3.
  - `GET /v1/images/{key}` → `302` auf presigned URL (15 Min gültig, Bucket
    bleibt privat).
  - `DELETE /v1/images/{key}` → löscht das Objekt.
- Credentials aus der Default-Chain des AWS SDK: lokal über Env-Variablen, in
  ECS automatisch über `taskRoleArn` — kein Code-Unterschied.

**Nachweis — live über den ALB getestet, Bucket `biztrips-images-851725257815`:**
```
$ curl -X POST http://biztrip-alb-479674530.us-east-1.elb.amazonaws.com/v1/images -F "file=@README.md"
HTTP/1.1 201
{"key":"e2dc0042-58d2-4c77-9589-5fa656c6b303.md"}

$ aws s3 ls s3://biztrips-images-851725257815/
2026-12-03 20:11:12       3338 e2dc0042-58d2-4c77-9589-5fa656c6b303.md

$ curl -I http://biztrip-alb-.../v1/images/e2dc0042-...md
HTTP/1.1 302                                    # presigned-URL-Redirect

$ curl -X DELETE http://biztrip-alb-.../v1/images/e2dc0042-...md
HTTP/1.1 204
$ aws s3 ls s3://biztrips-images-851725257815/   # leer - Objekt tatsächlich weg
```
Upload, Download-Redirect und Löschen funktionieren vollständig produktiv.

### Fehlerfälle berücksichtigt (Stufe 3)
Fehlen Credentials/Berechtigung, antwortet die API mit `502 Bad Gateway` statt
einem rohen `500`/Stacktrace (`SdkException` wird gefangen und als
`ImageStorageException` weitergegeben) — lokal mit absichtlich fehlenden
AWS-Credentials nachgewiesen.

### IAM Least-Privilege-Policy — technisch nicht durchsetzbar im Lab

AWS Academy erlaubt kein `iam:CreateRole` — nur die vorgegebene `LabRole`
(`taskRoleArn`/`executionRoleArn` in `task-definition.json`). Die inhaltliche
Least-Privilege-Policy liegt fertig in [`iam-s3-policy.json`](../iam-s3-policy.json),
beschränkt auf den konkreten Bucket `biztrips-images-851725257815`:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    { "Sid": "BiztripsImagesObjectAccess", "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"],
      "Resource": "arn:aws:s3:::biztrips-images-851725257815/*" },
    { "Sid": "BiztripsImagesListBucket", "Effect": "Allow",
      "Action": "s3:ListBucket", "Resource": "arn:aws:s3:::biztrips-images-851725257815" }
  ]
}
```

**Real getestet und blockiert:**
```
$ aws iam put-role-policy --role-name LabRole --policy-name biztrips-s3-least-privilege \
    --policy-document file://iam-s3-policy.json
AccessDenied: ... is not authorized to perform: iam:PutRolePolicy on resource: role LabRole
because no identity-based policy allows the iam:PutRolePolicy action
```

AWS Academy sperrt das Anhängen eigener Policies an `LabRole` komplett — exakt
dieselbe Kategorie Einschränkung wie bei Secrets Manager (Abschnitt 3). Die
Funktionalität selbst ist trotzdem bestätigt (siehe S3-Nachweis oben): `LabRole`
hat über die vorinstallierten `VocLabPolicy*`-Policies bereits vollen S3-Zugriff,
nur die *zusätzliche* Einschränkung auf genau diesen Bucket lässt sich im Lab
nicht technisch erzwingen, nur dokumentieren. In einem echten Account bekäme
der Task eine eigene, eng geschnittene Rolle statt einer geteilten `LabRole`.

## 5. ECS-Deployment Backend (Aufgabe 3)

**Bestehende Infrastruktur, live bestätigt:**

| Ressource | Name | Status (live geprüft) |
|---|---|---|
| ECR-Repository | `851725257815.dkr.ecr.us-east-1.amazonaws.com/biztrips` | Images vorhanden |
| ECS-Cluster | `biztrips-cluster` (gemeinsam mit Frontend) | ACTIVE |
| ECS-Service | `biztrips-service`, Task-Familie `biztrips` | 2/2 RUNNING |
| RDS | `biztrips-backend-db`, `db.t3.micro`, MariaDB 10.11 | available |
| Load Balancer | `biztrip-alb` → `biztrip-alb-479674530.us-east-1.elb.amazonaws.com` | active |
| S3-Bucket | `biztrips-images-851725257815` | vorhanden, privat |

### Stufe-3-Ausbau (robuste Konfiguration) in `task-definition.json`
- **Health-Check im Container**: `curl -f http://localhost/actuator/health`, alle
  30 s, `startPeriod: 60` (JVM-Kaltstart dauert länger als ein nginx-Start).
- **Ressourcenlimits**: `cpu: 512`, `memory: 1024`.
- **`awslogs-create-group: true`**: Log-Gruppe `/ecs/biztrips` automatisch angelegt.
- **`wait-for-service-stability: true`** im Workflow.
- **`taskRoleArn` zusätzlich zu `executionRoleArn`**: nötig, damit der Container
  selbst (nicht nur der ECS-Agent beim Image-Pull) über `LabRole` S3-Zugriff hat.

### Port 80 statt 8080
Der Container lauscht auf Port 80 (`ENV SERVER_PORT=80` im Dockerfile), passend
zur bestehenden Target-Group/ALB-Konfiguration. Lokal bleibt Port 8080 Standard.

**Nachweis:**
```
$ curl -I http://biztrip-alb-479674530.us-east-1.elb.amazonaws.com/actuator/health
HTTP/1.1 200 OK
$ curl http://biztrip-alb-479674530.us-east-1.elb.amazonaws.com/v1/trips
[{"id":1,"title":"BT01", ...}, ...]
```

## 6. Automatisiertes Redeploy bei Image-Änderung

Der `deploy-ecs`-Job läuft bei jedem Push auf `main` (bzw. Tag `v*.*.*`): neues
Image → ECR-Push → Task-Definition rendern → Passwort injizieren → Deploy mit
`wait-for-service-stability: true`. In dieser Session **live mehrfach
durchlaufen** (Task-Definition-Revisionen 4 → 5 → 6 → 7), inkl. zweier echter
Fehlschläge (RDS-Connection-Limit, Secrets-Manager-SCP) und ihrer Behebung —
der Job wird erst grün, wenn ECS das Rolling Deployment als stabil bestätigt.

## 7. Learner-Lab-Zugangsdaten — Prozess & OIDC-Vergleich

`aws-actions/configure-aws-credentials` mit drei temporären Session-Werten
statt `role-to-assume`, weil `iam:CreateOpenIDConnectProvider`/`iam:CreateRole`
im Learner Lab gesperrt sind.

### Gesetzte GitHub Secrets/Variables

| Secret | Scope | Zweck |
|---|---|---|
| `EC2_HOST`/`EC2_USER`/`EC2_SSH_KEY` | Environment `production` | EC2-Deploy (EX-01) |
| `DOCKERHUB_USERNAME`/`DOCKERHUB_TOKEN` | Repository-Secret | Docker Hub Push (EX-02) |
| `AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY`/`AWS_SESSION_TOKEN` | Repository-Secret | ECR/ECS (EX-03) |
| `DB_PASSWORD` | Repository-Secret | RDS-Passwort (Secrets-Manager-Ersatz, Abschnitt 3) |

Variablen `AWS_REGION`/`ECR_REPOSITORY`/`ECS_CLUSTER`/`ECS_SERVICE`/`ECS_CONTAINER_NAME`
haben im Workflow sinnvolle Defaults, die bereits zur echten Infrastruktur
passen — keine zusätzlichen Repo-Variablen nötig.

### Ablauf bei neuer Lab-Session (in dieser Session real mehrfach durchlaufen)

1. Learner Lab im Browser starten, **AWS Details** öffnen, `[default]`-Block kopieren.
2. Lokal: `~/.aws/credentials` überschreiben, prüfen mit `aws sts get-caller-identity`.
3. Die drei AWS-Secrets per `gh secret set` in GitHub aktualisieren.
4. **Zusätzlich prüfen, ob sich die EC2-Public-IP geändert hat**
   (`aws ec2 describe-instances`) und `EC2_HOST` ggf. nachziehen — in dieser
   Session tatsächlich passiert.
5. Fehlgeschlagenen Run erneut anstossen: `gh run rerun <run-id> --failed`.

### Vergleich zu OIDC (produktiver AWS-Account)

| | Learner Lab (diese Lösung) | OIDC (Produktion) |
|---|---|---|
| Credential-Typ | Temporäre Session-Werte, manuell in GitHub Secrets kopiert | Kurzlebiges Token, pro Run automatisch angefordert |
| Ablauf | Mit Lab-Session (Stunden), danach manuelles Update nötig | Kein Ablauf-Handling nötig |
| Zusatzproblem | EC2-Public-IP ändert sich bei jedem Lab-Neustart | Entfällt (keine EC2-SSH-Abhängigkeit nötig) |
| Grund für Learner Lab | `iam:CreateRole`/`CreateOpenIDConnectProvider` gesperrt | — |

## 8. Lokale Entwicklung (Aufgabe 4)

Backend eigenständig (`docker/docker-compose.yml`, Backend + MariaDB + phpMyAdmin):
```bash
docker compose -f docker/docker-compose.yml up -d
./mvnw spring-boot:run -Dspring-boot.run.profiles=mariadb
```

**Zusammen mit Frontend+DB — vollständig getestet** (`compose/docker-compose.yml`
im `RefCard-05-Frontend`-Repo, mit dem aktuellen `jonas30/biztrips-backend:latest`-Image):
```bash
cd RefCard-05-Frontend/compose
docker compose up -d
# DB (healthy) -> Backend (200, Schema automatisch angelegt) -> Frontend (200)
```
Der ursprünglich dokumentierte Schema-Fehler (Abschnitt 3) ist behoben —
Nachweis mit frischem Volume, kein Alt-Schema, Demo-Daten korrekt geseedet.

## 9. Bekannte Grenzen

- **IAM Least-Privilege nicht technisch durchsetzbar** (Abschnitt 4) — Learner-Lab-SCP
  verbietet `iam:PutRolePolicy` auf `LabRole`. Policy ist fertig dokumentiert,
  Funktionalität über `LabRole`s bestehende Rechte bestätigt.
- **Secrets Manager nicht nutzbar** (Abschnitt 3) — Learner-Lab-SCP verbietet
  `secretsmanager:GetSecretValue` für die Task-Rolle. DB-Passwort läuft stattdessen
  über ein GitHub Secret, zur Deploy-Zeit injiziert.
- **Frontend `VITE_API_BASE_URL`**: Muss im `RefCard-05-Frontend`-Repo auf
  `http://biztrip-alb-479674530.us-east-1.elb.amazonaws.com` aktualisiert werden,
  damit die live deployte React-App gegen das echte Backend spricht (bisher auf
  `localhost:8080`) — das ist ein Schritt im Frontend-Repo, nicht hier.
- **EC2-Public-IP ändert sich bei jedem Learner-Lab-Neustart** (Abschnitt 2/7) —
  muss manuell nachgezogen werden, kein automatisierbarer Workaround ohne
  Elastic IP (die Learner Lab i. d. R. ebenfalls einschränkt/begrenzt).

## 10. Screenshot-Checkliste

Dateien unter `docs/screenshots/` ablegen, exakt unter diesen Namen:

| # | Datei | Inhalt |
|---|---|---|
| 1 | `01-github-actions-run.png` | GitHub Actions — alle 5 Jobs grün (`test`, `build`, `deploy`, `docker`, `deploy-ecs`) |
| 2 | `02-github-commits.png` | Commit-Verlauf (`git log` bzw. GitHub-Ansicht) mit erkennbaren Einzelschritten EX-01/02/03 + RDS/S3-Fix |
| 3 | `03-dockerhub-tags.png` | Docker Hub Tags von `jonas30/biztrips-backend` (prod01/latest/sha-Tag) |
| 4 | `04-ecr-repository.png` | AWS Console → ECR → Repository `biztrips`, Images mit SHA-Tags |
| 5 | `05-ecs-service.png` | AWS Console → ECS → Service `biztrips-service`, 2/2 RUNNING |
| 6 | `06-rds-instance.png` | AWS Console → RDS → `biztrips-backend-db`, Status „Available" |
| 7 | `07-s3-bucket.png` | AWS Console → S3 → `biztrips-images-851725257815`, Objektliste |
| 8 | `08-iam-labrole.png` | AWS Console → IAM → `LabRole` → angehängte Policies (zeigt die `VocLabPolicy*`, die den S3-Zugriff tatsächlich ermöglichen) |
| 9 | `09-alb-health.png` | Browser/Postman: `GET http://biztrip-alb-479674530.us-east-1.elb.amazonaws.com/actuator/health` → `200 UP` |
| 10 | `10-git-tag.png` | GitHub → Tags → `v1.0.0` |
