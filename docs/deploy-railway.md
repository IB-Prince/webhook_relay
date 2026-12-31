# Put the demo on Railway

This puts a public demo on Railway's Free plan: one app, one PostgreSQL database, sample data only. Never use it for real
events, because demo mode erases the database at every start and at midnight UTC.

**Cost.** The Free plan includes $5 of usage a month and needs no payment card. When the $5 is used up, the demo stops
until the next month. A copy running on our own computer, without visitors, came to about $4 at Railway's prices of
December 2026. New accounts start with a 30-day trial, which has one $5 credit.

Railway changes its pages and prices, so names may differ a little from the ones below.

## 1. Prepare

1. Push the code to GitHub.
2. Create the secrets on your computer and keep them in a password manager:

   ```bash
   echo "database:   $(openssl rand -hex 24)"
   echo "admin:      $(openssl rand -hex 24)"
   echo "encryption: $(openssl rand -hex 32)"
   ```

3. Sign up at [railway.com](https://railway.com) with GitHub, which gives the trial full network access.

## 2. Set the alert first

In the workspace settings, open **Usage** and set a custom email alert at **$4**. The hard limit starts at $10, so it is
no use here: the Free plan stops at $5 by itself.

## 3. Create the database

1. Create an empty project, then add a service from the **Docker image** `postgres:18-alpine`. This is the version the
   tests use.
2. Name the service `Postgres`. The app's variables refer to that name.
3. Attach a volume with the mount path `/var/lib/postgresql`.
4. Under **Variables**, open the raw editor, paste this and fill in the password:

   ```properties
   POSTGRES_DB=relay
   POSTGRES_USER=relay
   POSTGRES_PASSWORD=
   POSTGRES_INITDB_ARGS=-c shared_buffers=16MB -c max_wal_size=64MB -c min_wal_size=32MB
   ```

5. Deploy it. Do not add a domain or a TCP proxy: only the app needs the database.

The last variable keeps memory and disk use small. It works only when the database is created, so set it before the first
deployment.

## 4. Create the app

1. Add a service from the GitHub repository. Railway finds the `Dockerfile` by itself.
2. Under **Variables**, open the raw editor, paste this and fill in the two secrets:

   ```properties
   PORT=8080
   RELAY_DEMO=true
   RELAY_ADMIN_PASSWORD=
   RELAY_ENCRYPTION_KEY=
   SPRING_DATASOURCE_URL=jdbc:postgresql://${{Postgres.RAILWAY_PRIVATE_DOMAIN}}:5432/relay
   SPRING_DATASOURCE_USERNAME=relay
   SPRING_DATASOURCE_PASSWORD=${{Postgres.POSTGRES_PASSWORD}}
   SERVER_FORWARD_HEADERS_STRATEGY=framework
   SERVER_TOMCAT_THREADS_MAX=20
   JAVA_TOOL_OPTIONS=-Xmx80m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+ExitOnOutOfMemoryError
   ```

3. In the settings, set the health check path to `/actuator/health/liveness`. This one does not depend on the database
   and is never refused by the rate limits.
4. Deploy it. The log should contain `The demo data was reset`.
5. Under **Networking**, generate a domain with the target port 8080.
6. Seal `RELAY_ADMIN_PASSWORD` and `RELAY_ENCRYPTION_KEY` in the variables' menus, so that nobody can read them there.

## 5. Check it

```bash
DEMO=https://YOUR-DOMAIN.up.railway.app

curl $DEMO/actuator/health   # {"groups":[...],"status":"UP"}
curl $DEMO/api/stats         # "dead" reaches 4 in a minute or two
curl -X POST -H 'content-type: application/json' -d '{"name":"x"}' $DEMO/api/sources   # 401
```

Now check that a visitor cannot avoid the limits by inventing addresses:

```bash
for i in $(seq 25); do
  curl -s -o /dev/null -w '%{http_code}\n' -X POST -H "X-Real-IP: 198.51.100.$i" \
    $DEMO/api/deliveries/00000000-0000-0000-0000-000000000001/replay
done | sort | uniq -c
```

If all 25 requests ran within one minute, the right answer is 20 times 404 and 5 times 429. If it is 25 times 404, wait a
minute and try again. If it still is, Railway passes on invented addresses, and only the limits for all visitors together
protect the demo.

Look at **Usage** after a day. If the estimate for the month is above $5, the demo will stop before the month ends.

## Good to know

- **Every push to `main` deploys again** and resets the data. For about a minute the old and the new version share the
  database, so the samples can show a few extra failed attempts until the next reset.
- **Do not add your own sources.** The app refuses to start when it finds a source that is not a sample, so that it can
  never erase real data.
- **To stop the demo,** delete the project. That also deletes its database.
