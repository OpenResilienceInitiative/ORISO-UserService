# ADR-US-1959 · Bound conversation and administration requests

Proposed for UserService review in [#1959](https://github.com/OpenResilienceInitiative/ORISO-UserService/issues/1959).
This is a service draft. No platform ADR number or approval has been assigned.

## Decision for review

A large request can hold a worker, load thousands of profiles and create very
large SQL statements. Put explicit limits on work requested in one HTTP call.
Keep existing page defaults. Reject values over a hard limit with HTTP 400 so
that a client cannot mistake a truncated response for a complete export.

| GET paths relative to the application | Parameter | Maximum | Impact |
| --- | --- | ---: | --- |
| `/users/sessions/consultants`, `/users/sessions/teams` | `count` | 1,000 | Split a long refresh into smaller windows. |
| `/conversations/consultants/enquiries/registered`, `/conversations/consultants/enquiries/anonymous` | `count` | 1,000 | Advance each feed by its source offset. One ID may appear in both. |
| `/conversations/consultants/mymessages/archive`, `/conversations/consultants/teamsessions/archive` | `count` | 1,000 | Keep the same offset and count semantics as the active list. |
| `/users/consultants/search`, `/useradmin/agencyadmins`, `/useradmin/agencyadmins/search`, `/useradmin/consultants`, `/useradmin/sessions`, `/useradmin/tenantadmins/search` | `perPage` | 10,000 | Preserve existing large Admin requests. Iterate over pages for larger exports. |
| `/users/chat-series/{seriesId}/occurrences` | `limit` | 100 | Publish the existing runtime check. |

These are request maxima in OpenAPI. Two legacy administration routes accept
larger requests but cap the returned rows at 100. Their descriptions and
`x-server-maximum` record that behaviour without causing generated clients to
reject previously valid requests. A bounded response alone does not ensure a
bounded database query. The active lists and enquiry readers perform separate
selection and page-level work.

## Compatibility and rollout

1. Review the specific warnings in `scripts/contracts/accepted-breaking-changes.txt`.
   They name each path, query parameter and limit. Other compatibility changes
   still fail the contract check.
2. Ship the Frontend windowing change before enforcing the 1,000-row limit.
   The new client can use the existing enquiry APIs while the counts route is
   absent. Check external consumers and watch HTTP 400 rates by route. The
   absence of larger literals in the local clients does not cover third parties.
3. Exercise one full page and one request above each limit, an empty last
   page and a refresh spanning two windows. Check that the client retains
   previous data on a failed second request.
4. If a necessary client cannot page yet, keep the previous server version
   until it is ready. Remove the per-operation compatibility entries after all
   long-lived branches have the new specifications, following the existing
   provider policy.
