# Zuul Service
### API Gateway
API Gateway provides a unified interface for a set of microservices so that clients do not need to know about all the details of microservices internals.

UPYOG uses Zuul as an edge service that proxies requests to multiple back-end services. It provides a unified “front door” to our ecosystem.
This allows any browser, mobile app or other user interface to consume underlying services.

### DB UML Diagram

- NA

### Service Dependencies
- Access Control Service (egov-accesscontrol)
- User Service (egov-user)

### Swagger API Contract

- NA

## Service Details
**UPYOG** uses **Netflix ZUUL** as API Gateway.

**Functionality**
- Provides easier API interface to clients
- Can be used to prevent exposing the internal micro-services structure to outside world.
- Allows to refactor microservices without forcing the clients to refactor consuming logic
- Can centralize cross-cutting concerns like security, monitoring, rate limiting etc

**ZUUL Components**

Zuul has mainly four types of filters that enable us to intercept the traffic in different timeline of the request processing for any particular transaction.
We can add any number of filters for a particular url pattern.

- pre filters – are invoked before the request is routed.
- post filters – are invoked after the request has been routed.
- route filters – are used to route the request.
- error filters – are invoked when an error occurs while handling the request.

**Features**
- Microservice authentication and security
- Authorization
- API Routing
- Open APIs using Whitelisting
- RBAC filter
- Logout filter for finance module
- Property module tax calculation filter for firecess
- Request enrichment filter:
- Addition of co-relation id
- Addition of authenticated user’s userinfo to requestInfo.
- Error filter:
    - Error response formatting
- Validation Filter to check if a tenant of a particular module is enabled or not.
- Multitenancy Validation Filter. Take the tenant id from Req body or Query Param and validate against additional tenant role or primary tenant role.
- Devops efficiency: API Response time logging and Send notification if it is taking more time.
- Rate Throttling

**Routing Property**

For each service, below mentioned property has to be add in **`routes.properties`**
```ini
-zuul.routes.{serviceName}.path = /{context path of service}/**
-zuul.routes.{serviceName}.stripPrefix = {true/false}
-zuul.routes.{serviceName}.url = {service host name}
```

**Rate Limiting Property**

For endpoints which requires rate throttling, below mentioned property has to be added in **`limiter.properties`**
```ini
-zuul.ratelimit.policy-list.{serviceName}[0].limit={request number limit per refresh interval window}
-zuul.ratelimit.policy-list.{serviceName}[0].quota={request time limit per refresh interval window (in seconds)}
-zuul.ratelimit.policy-list.{serviceName}[0].refresh-interval={refresh interval in seconds}
-zuul.ratelimit.policy-list.{serviceName}[0].type[0]=url={url of API endpoint}
-zuul.ratelimit.policy-list.{serviceName}[0].type[1]={type of throttling eg: user, origin etc.}
```

### Kafka Consumers

- NA

### Login audit and safe error responses

`POST /user-otp/v1/_send` emits one `LOGIN_AUDIT` JSON line independently of
`EVENTLOG_ENABLED` and the Kafka event URL whitelist. Kafka event publishing remains
controlled by those existing settings; it does not need to be enabled for Grafana.
The audit records OTP-send attempts, not completed authenticated sessions.

The audit contains only `timestamp`, `method`, `url`, `statusCode`, `loginUser`, and
`clientIp`. Request/response bodies, query strings, referrers, and tokens are excluded.
`loginUser` is a validated mobile number; private, loopback, link-local, multicast,
and malformed IPs are omitted. The trusted ingress must overwrite client-supplied
`X-Real-IP` and `X-Forwarded-For` headers before forwarding to Zuul, and direct access
to Zuul must be restricted. These headers alone do not prove a client's identity.
Restrict Grafana/Loki access because mobile numbers and public IPs are personal data.

Gateway exceptions and upstream HTTP 5xx responses use the existing `Errors` JSON
envelope with a safe `message`, preserving the HTTP status. Frontends should display
`Errors[0].message` rather than an exception name or raw response. HTTP 502/503 use
a service-unavailable message; HTTP 504 uses a timeout message; other server errors
use a generic retry message. Diagnostic exception details remain in server logs.
Ordinary validation/authentication responses remain unchanged. Proxy and server
identification headers are not forwarded. This does not sanitize arbitrary successful
application payloads or headers added later by the ingress.

Build and deploy the updated **organization repository** Zuul image to activate
these changes. Pushing source alone does not update running pods or recover missing
historical audit events.

### Kafka Producers

- NA
