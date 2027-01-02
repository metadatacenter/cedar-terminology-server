# CEDAR Terminology Server

Deployable Dropwizard application module for `cedar-terminology-server`.

For normal development, start the service with `cedarcli native start microservice terminology`
(or `cedarcli native start all`). To launch the shaded JAR directly with Java 21 and the CEDAR
native profile loaded:

```bash
java \
  -jar "$CEDAR_HOME/cedar-terminology-server/cedar-terminology-server-application/target/cedar-terminology-server-application-*.jar" \
  server \
  "$CEDAR_HOME/cedar-terminology-server/cedar-terminology-server-application/src/main/resources/config.yml"
```

Default local ports:

- Application: `http://127.0.0.1:9004/`
- Admin (health check at `/healthcheck`): `http://127.0.0.1:9104/`

See the [CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md)
for full setup, build, and runtime instructions.
