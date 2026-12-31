# Guide

How to run, operate and understand the relay. For an overview, start with the [README](../README.md).

## Run it

```bash
cp .env.example .env
```

Fill in `.env`:

| Setting | Value |
|---|---|
| `POSTGRES_PASSWORD` | Choose it before the first start; PostgreSQL keeps the first one |
| `RELAY_ADMIN_USERNAME` | `admin` unless you change it |
| `RELAY_ADMIN_PASSWORD` | At least 12 characters |
| `RELAY_ENCRYPTION_KEY` | Output of `openssl rand -hex 32`. Back it up: without it, stored signing secrets cannot be read |
| `RELAY_PORT` | Port on your computer, 8080 by default |
| `RELAY_ALLOWED_PRIVATE_ADDRESSES` | Empty by default. Private networks that destinations may use, such as `172.30.0.0/16` |
| `RELAY_RETENTION_DAYS` | Empty by default, which keeps every event. At least 7. See [Delete old events](#delete-old-events) |
| `RELAY_DEMO` | `false` by default. `true` is only for a public demo with an empty database: anyone can view everything and replay without a login, and **the database is erased** and refilled with samples at every start and at midnight UTC. Requests are also limited, per visitor and in total |

Then start it:

```bash
docker compose up --build
```

- Dashboard: `http://localhost:8080`
- API documentation: `http://localhost:8080/swagger-ui.html`
- Health: `http://localhost:8080/actuator/health`

The port is open only to your own computer. Put a proxy with HTTPS in front before exposing it.

### Put it on the internet

[`deploy/nginx.conf`](../deploy/nginx.conf) is an example for nginx installed on the same computer. It adds HTTPS and limits
requests that carry a login to 1 per second per address, with bursts of 20; the rest get a 429. Events are not limited.

An attacker with many addresses gets that limit for each one, so use a long random admin password, such as the output of
`openssl rand -base64 24`.

To show the relay to visitors with sample data only, see [Put the demo on Railway](deploy-railway.md).

## What is sent and passed on

Signatures follow [Standard Webhooks](https://www.standardwebhooks.com/): HMAC-SHA256 over `id.timestamp.body`, using the
bytes after `whsec_` as the key. The [README](../README.md#api-examples) shows how to sign and send an event.

The relay signs what it sends in the same way, with the destination's secret and a new timestamp. A receiver therefore
cannot send fake events to the relay.

The body is passed on byte for byte, with its `Content-Type` and `Content-Encoding`. Other headers are not passed on.

## Delivery is at least once

**A destination can receive the same event more than once.** If the relay stops after a destination accepts an event but
before the result is saved, it cannot know the event arrived, so it sends it again. Slow answers and manual replays can
also cause repeats.

Every receiver should therefore:

1. Check `webhook-signature` and `webhook-timestamp`.
2. Ignore a `webhook-id` it has already handled. The ID stays the same for every retry and replay.
3. Answer with a 2xx status within 15 seconds.

[`demo/Demo.java`](../demo/Demo.java) contains a small receiver that does this. Events can also arrive out of order.

## Stop a destination or replace a secret

```bash
curl -u admin -X PATCH -H 'content-type: application/json' -d '{"enabled":false}' \
  http://localhost:8080/api/sources/SOURCE_ID/destinations/DESTINATION_ID

curl -u admin -X POST http://localhost:8080/api/sources/SOURCE_ID/secret

curl -u admin -X POST http://localhost:8080/api/sources/SOURCE_ID/destinations/DESTINATION_ID/secret
```

Disabling a destination pauses the deliveries already waiting for it, and `{"enabled":true}` resumes them. A request that
is already being sent will finish. Events that arrive while it is disabled are not sent to it, even later.

A new secret is shown once and replaces the old one immediately, so update the sender or the receiver at the same time.
Deliveries already waiting are signed with the destination's new secret.

Destinations added before they had their own secret still use a copy of their source's. Replace the source's secret once
to separate them; the receivers do not have to change anything.

## Watch for problems

```bash
curl -u admin http://localhost:8080/api/stats
```

| Field | Meaning |
|---|---|
| `dead` | Deliveries that failed eight times and need a replay. The dashboard shows this number too |
| `waiting` | Deliveries waiting for an attempt, including those of disabled destinations |
| `oldestOverdueSeconds` | How long the oldest due delivery has waited, ignoring disabled destinations. It should stay near 0 |

Each new dead letter is also logged as a warning. The health endpoint stays `UP`, because one broken receiver does not
mean the relay is broken. The relay does not send alerts itself.

## Delete old events

Set `RELAY_RETENTION_DAYS=30` to delete events received more than 30 days ago, together with their attempts. The relay
checks at startup and then every hour. Deleted events cannot be recovered or replayed.

An event is deleted only if all its deliveries succeeded or it had no destination. Events with a waiting or dead delivery
stay until it has been delivered, however old they are.

After that the relay no longer knows the event's ID, so if the sender sends it again, it is delivered again.

## How it works

1. **Receive.** The signature and a timestamp no more than 5 minutes off are checked. The event and one delivery per
   destination are saved in one transaction, and only then is 202 returned. A unique constraint on source and event ID
   makes duplicates harmless. Reusing an ID with a different body returns 409, because the new body is not stored.
2. **Claim.** A worker takes a due delivery with `FOR UPDATE SKIP LOCKED`, so workers never wait for each other or take
   the same row. It marks the row with a 60-second lease and a random token, then commits.
3. **Send.** The request is sent with no database lock held, and has 15 seconds in total. Redirects are not followed.
4. **Finish.** The result is saved only if the token still matches. Any 2xx is a success; everything else is retried.
5. **Recover.** If a worker disappears, its lease runs out and the delivery goes back in the queue.

If the relay itself cannot prepare a request, for example because the encryption key is wrong, the attempt is not counted.
The delivery waits and is tried again until the fault is fixed, with an error in the log each time.

| After failed attempt | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 |
|---|---|---|---|---|---|---|---|---|
| Longest wait | 30 s | 2 min | 8 min | 32 min | 2 h 8 min | 6 h | 6 h | dead letter |

Each wait is randomly shortened by up to half, so retries do not all arrive together. A replay starts a new run of eight
attempts and keeps the old ones.

**Private addresses.** Destinations that resolve to private, local or other special addresses are rejected when they are
added, and checked again on every connection, because DNS can change in between.

**Secrets.** Signing secrets are encrypted with AES-256-GCM. They cannot be hashed, because signing needs the original.

## What has been tested

```bash
sh mvnw verify
```

The tests need Docker, because they run against real PostgreSQL. Among other things they check that:

- the same event sent 50 times at once is stored once;
- eight workers claim 400 deliveries without any overlap;
- a destination that fails twice and then recovers receives the event;
- a bad signature, an old timestamp and a private address are rejected.

We also killed the running container in the middle of a request. The delivery was recovered 64 seconds after it started
and succeeded on the second attempt; the destination received it twice, as described above. Speed has not been measured.
