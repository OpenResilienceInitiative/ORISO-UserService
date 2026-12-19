# UserService calls to AgencyService

Keep `AGENCY_SERVICE_API_URL=https://<global.domainName>/service`. Changing this
one setting also moves Matrix account reads, notification contacts and deletion
audit acknowledgements. A direct connection can change tenant resolution and
skip the account-inactivity check. The chart alone cannot tell us whether the
configured hostname takes traffic outside the cluster.

## What differs

| Check | Current route | Direct service |
|---|---|---|
| Host and path | NGINX and opt-in Traefik match the global host and remove `/service` for `/agencies`, `/agencyadmin` and `/internal`. | The service maps port 8080 to 8084. The separate admin client uses `http://agencyservice.<namespace>:8080` without `/service`. |
| Account suspension | With `global.accountInactivity.accessGateEnabled`, both controllers ask UserService for a decision before forwarding. They pass Authorization, Cookie, X-Tenant-Id and tenantId. | A direct call omits this check. A valid JWT can outlive a suspension. |
| Tenant resolution | A request without an explicit `tenantId` can depend on the first label of the public host in multi-domain mode. | The first label becomes `agencyservice` on a dotted service name. The bare name provides no subdomain. |
| Transport | HTTPS to the configured host. TLS termination and connection reuse depend on the installation. | The admin URL uses HTTP. Verify transport protection before considering any additional credential-bearing calls. |

AgencyService's `TenantResolverService` treats an authenticated nonzero tenant
differently by mode. With a single domain it uses the token tenant. With
multiple domains it cross-checks the claim against the `tenantId` header or,
if absent, the subdomain. For anonymous requests the header takes precedence.
In single-domain mode the resolver can then use `agencyId` or the configured
main tenant. UserService's `TenantHeaderSupplier` only adds `tenantId` when
multitenancy is enabled and a tenant context is available. The gate's
`X-Tenant-Id` header does not replace this check.

The generated client may call public routes without a bearer token. Contact,
Matrix and outbox clients have distinct service identity requirements. Keep
the existing CSRF cookie/header pair. AgencyService's `StatelessCsrfFilter`
exempts safe methods and requests with a nonempty bearer header from its
cookie comparison. JWT validity, tenant scope and task permissions still
require separate checks.

## Reproduce locally

From the UserService root, use Helm 3, Python 3.10+ and PyYAML. The optional
timing run also needs OpenSSL. Use a trusted sibling chart checkout.

```sh
python3 tests/load/agency_route_probe.py ../ORISO-Helm
python3 tests/load/agency_route_probe.py ../ORISO-Helm --samples 200
```

The first command renders selected chart templates with synthetic fixtures
across both domain modes, with and without the gate. It checks Deployment
references, ConfigMaps, ports, controller routes and gate wiring. It never
loads local secrets or contacts Kubernetes. The second command also starts
two loopback listeners on ephemeral ports, creates a temporary certificate,
and alternates identical HTTP/1.1 reads directly and through a Python TLS
proxy. It checks the observed Host, forwarding of fake headers and equal
responses. Fresh samples open new connections on both legs. Reused samples
keep both connections open. Each series excludes five warm-up requests.

This isolates one proxy hop on a shared machine. It does not exercise ORISO
authorization, real ingress controllers, cluster DNS, Java connection pooling
or the optional gate. Use the results only to check the measurement method.
For the service-side rules, run the sibling AgencyService tests separately.

```sh
(cd ../ORISO-AgencyService && ./mvnw -B -Dtest=TenantResolverServiceTest,MultitenancyWithSingleDomainTenantResolverTest,SubdomainTenantResolverTest,SubdomainExtractorTest,StatelessCsrfFilterTest test)
```

## Evidence needed before changing the route

1. In an authorized isolated installation, correlate the UserService client
   span with ingress, optional access check and AgencyService server spans.
   Establish the actual DNS destination, redirects and TLS termination.
   Record DNS, connection, TLS handshake, proxy, gate and upstream time where
   instrumented. A client/server duration difference alone cannot isolate TLS.
2. Compare equal payloads, pod limits, concurrency and cache states. Group
   fresh and reused connections separately. Report sample counts, p50, p95,
   p99, errors and retries per operation. The existing
   `userservice.outbound.http.calls` and `userservice.outbound.http.latency`
   group by host, method and outcome. They cannot distinguish agency requests
   from other calls to the same host. Retain only aggregates and route
   templates. Exclude credentials, concrete URLs, tenant and agency IDs.
3. Compare responses and denials for anonymous, active, suspended and task
   identities across two tenants and both domain modes. Check absent,
   matching and conflicting tenant headers, CSRF failures, task scope, and
   gate rejection or outage. Verify that write requests are never replayed
   to compare routes. Keep the current path until authorization, tenant scope,
   transport protection and a measurable latency benefit are established.
