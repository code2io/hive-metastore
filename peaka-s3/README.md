# peaka-s3: one metastore, many buckets

The metastore creates and checks the directories of databases and tables itself, through Hadoop's
S3A, so it needs a key for every bucket it touches. Without this module that key is one global
`fs.s3a.access.key` / `fs.s3a.endpoint`: one metastore, one account.

`PeakaS3ClientFactory` replaces S3A's client factory. When S3A opens a bucket, the factory reads
that bucket's endpoint, region, path style and key from Peaka's secret store and builds the client
with them. A new bucket needs no change to the metastore and no restart.

## Turning it on

```xml
<property><name>fs.s3a.s3.client.factory.impl</name><value>com.peaka.hms.s3.PeakaS3ClientFactory</value></property>
<property><name>peaka.s3.secret-store.url</name><value>http://secret-store-service.test-svc:8080</value></property>
```

| Property | Default | Meaning |
|---|---|---|
| `peaka.s3.secret-store.url` | (required) | Secret store base URL |
| `peaka.s3.secret-store.key` | `hms-s3` | Secret store key holding the buckets |
| `peaka.s3.cache-ttl` | `300s` | How long a bucket's settings are kept; a rotated key is used within this time |
| `peaka.s3.missing-ttl` | `30s` | How long "not registered" is kept |
| `peaka.s3.stale-for` | `3600s` | After the TTL, how long the last answer keeps serving while the store does not answer |
| `peaka.s3.request-timeout` | `10s` | Secret store request timeout |
| `peaka.s3.require-registered-bucket` | `true` | Refuse buckets the store does not know. `false`: they get the configuration's global `fs.s3a.*` settings, as without this module (for a metastore that also serves Peaka's own storage) |

## What the store holds

Key `hms-s3`, path `/buckets/<bucket>`:

```json
{"accessKey": "...", "secretKey": "...", "sessionToken": null,
 "endpoint": "https://s3.us-east-2.amazonaws.com", "region": "us-east-2", "pathStyleAccess": false}
```

`endpoint` and `region` may be left out for AWS (S3A's cross-region defaults apply). MinIO and
other S3-compatible stores name their endpoint and usually want `pathStyleAccess: true`.

Write it with the store's own API (`POST /secret` with `key`, `path`, `value`); never put the key
in this repository, the chart or a ConfigMap.

## Limits

- The metastore sees only `s3a://<bucket>/...`, so the bucket name is the lookup key: two
  registrations of the same bucket name on different endpoints cannot both be served.
- Endpoint and region are read when S3A opens the bucket and kept for the life of that filesystem
  instance (S3A caches it). A changed endpoint needs a metastore restart; a changed key does not.
- Only the metastore's own S3 calls go through this. Trino reads and writes data with the
  catalog's own `s3.*` properties.
