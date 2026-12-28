# Architecture & Design

## 1. System Context

The **CCE Intelligence Service** is the delivery engine of the CCE platform. It consumes **self-contained** intelligence trigger events published by the Compliance Service via Kafka, resolves routing via **destination-adaptor mappings**, builds FHIR-compliant payloads, and delivers actions to registered **Receiver Adaptors** via webhook.

> All REST requests arrive via the **CCE Gateway Service**, which validates OAuth tokens and enforces scopes (`intelligence-deliveries:read|write`, `destination-adaptor-mappings:read|write`, `admin`). The Intelligence Service does not handle authentication or authorization.

```mermaid
graph TB
    subgraph Dependent Services
        GATEWAY["CCE Gateway Service<br/>(Auth & Routing)"]
        RECEIVER_WH["Receiver Adaptors<br/>(Webhook endpoints)"]
    end

    subgraph CCE Intelligence Service
        CONSUMER["Intelligence Trigger<br/>Consumer"]
        ENGINE["Intelligence Engine<br/>(Core Orchestrator)"]
        BUILDER["FHIR Payload Builder<br/>(CommunicationRequest / Task / ServiceRequest passthrough)"]
        ROUTER["Destination Router<br/>(destination_adaptor_mapping)"]
        DISPATCHER["Action Dispatcher"]
        TRACKER["Intelligence Delivery Tracker"]
        API["REST API<br/>(Spring MVC)"]
    end

    subgraph Shared Infrastructure
        DB[("PostgreSQL 16<br/>(ccedb)")]
        KAFKA["Apache Kafka"]
    end

    subgraph CCE Compliance Service
        COMPLIANCE["Compliance Engine<br/>(publishes triggers)"]
    end

    COMPLIANCE --> KAFKA
    KAFKA -->|"cce.intelligence.triggers"| CONSUMER
    CONSUMER --> ENGINE
    ENGINE --> BUILDER
    ENGINE --> ROUTER
    ROUTER --> DB
    ROUTER --> DISPATCHER
    DISPATCHER --> RECEIVER_WH
    DISPATCHER --> TRACKER
    TRACKER --> DB
    API --> DB
    GATEWAY -->|"Authenticated Requests"| API

    classDef service fill:#4A90D9,stroke:#2C5F8A,color:white
    classDef external fill:#7B8D8E,stroke:#566573,color:white
    classDef data fill:#27AE60,stroke:#1E8449,color:white
    classDef broker fill:#E67E22,stroke:#D35400,color:white

    class CONSUMER,ENGINE,BUILDER,ROUTER,DISPATCHER,TRACKER,API service
    class GATEWAY,RECEIVER_WH external
    class DB data
    class KAFKA,COMPLIANCE broker
```

**This service does NOT handle:** event ingestion (Collector), protocol matching (Compliance), time-based transitions (Scheduler), analytics dashboards (Insights), or authentication/authorization (Gateway).

---

## 1.1 Compliance Service Contract

The **CCE Compliance Service** (release-1.0.0+) is the upstream publisher. When a step's status changes, the Compliance Service's `IntelligenceActionEvaluator` evaluates PlanDefinition intelligence actions, resolves all metadata (action type, severity, intelligence destination, protocol definition), creates `IntelligenceEventLog` records (`published=false` → `true`), and publishes a **self-contained** `IntelligenceTriggerEvent` to `cce.intelligence.triggers`.

```mermaid
sequenceDiagram
    participant CS as Compliance Service
    participant Kafka as Apache Kafka
    participant IS as Intelligence Service
    participant RA as Receiver Adaptors

    CS->>CS: Step state change detected (due, overdue, missed, or completed)
    CS->>CS: Evaluate intelligence action conditions
    CS->>CS: Resolve actionType, severity, intelligenceDestination, protocolDefinitionId
    CS->>CS: Create IntelligenceEventLog (published=false → true)
    CS->>Kafka: Publish IntelligenceTriggerEvent (fat event)
    Note over CS,Kafka: Event carries all metadata — no<br/>Compliance table reads needed by IS
    Kafka->>IS: Deliver trigger event
    IS->>IS: Resolve destination routing, build FHIR payload
    IS->>RA: Webhook delivery to mapped Receiver Adaptor
```

#### Ownership Boundaries

| Aspect | Owner | Details |
|---|---|---|
| **Intelligence action evaluation** | Compliance Service | Evaluates PlanDefinition conditions, resolves all metadata, publishes self-contained triggers to Kafka |
| **`action_definition` table** | Compliance Service | FHIR ActivityDefinition resources — **not accessed** by Intelligence Service at runtime |
| **`intelligence_event_log` table** | Compliance Service | Tracks intelligence action execution and evaluation context. `intelligence_event_log.id` maps to `intelligenceEventId` in the trigger event — stored in `intelligence_delivery` for traceability only |
| **Trigger consumption & routing** | Intelligence Service | Consumes self-contained triggers, resolves destination → adaptor mapping, delivers via webhook |
| **`receiver_adaptor` table** | Intelligence Service | Registered webhook endpoints (FHIR Endpoint resource in `definition` column) |
| **`destination_adaptor_mapping` table** | Intelligence Service | 1:1 routing map (destination → adaptor) |
| **`intelligence_delivery` table** | Intelligence Service | Delivery lifecycle per (intelligence_event × adaptor); `intelligence_event_id` stored for traceability (maps to `intelligence_event_log.id`, not a runtime FK) |
| **`intelligence_delivery_audit_log` table** | Intelligence Service | Audit trail for delivery operations |

> **Key invariant:** The Compliance Service evaluates *when* to act, *what* action to take, and publishes a self-contained trigger event with all resolved metadata. The Intelligence Service decides *where* to deliver it (destination-based routing via `destination_adaptor_mapping`) and *how* (FHIR payload + webhook to receiver adaptors). This separation allows routing to evolve independently of clinical logic, and the fat event design eliminates all cross-service runtime dependencies.

---

## 2. Technology Stack

| Concern | Technology | Version |
|---------|------------|---------|
| Language | Java | 21 (LTS) |
| Framework | Spring Boot | 4.2.x |
| Build tool | Gradle | 9.x |
| Database | PostgreSQL | 16+ (shared `ccedb` database) |
| Message broker | Apache Kafka | 3.7+ (KRaft mode) |
| DB access | Spring Data JPA + Hibernate 7.4 | (Spring Boot managed) |
| DB migration | Flyway | (Spring Boot managed) |
| Connection pool | HikariCP | (Spring Boot default) |
| Expression evaluation | ~~Apache Johnzon JsonLogic~~ | ~~2.0.2~~ | *Removed — evaluation handled by Compliance Service* |
| HTTP client | Spring WebClient (reactive, non-blocking) | (Spring Boot managed) |
| Observability | Micrometer + Prometheus | (Spring Boot managed) |
| JSON | Jackson 3 (`tools.jackson`), with Jackson 3's defaults: the fields of a REST response or Kafka message are sorted A-Z; a body with extra content after the JSON is refused as invalid JSON | (Spring Boot managed) |
| Testing | JUnit 6, MockMvc, MockWebServer, H2 | |

### Key Gradle Dependencies

```groovy
// Spring Boot starters
implementation 'org.springframework.boot:spring-boot-starter-webmvc'
implementation 'org.springframework.boot:spring-boot-starter-data-jpa'
implementation 'org.springframework.boot:spring-boot-starter-actuator'
implementation 'org.springframework.boot:spring-boot-starter-validation'
implementation 'org.springframework.boot:spring-boot-starter-webflux'  // WebClient for webhook delivery
implementation 'org.springframework.boot:spring-boot-starter-kafka'

// Database
runtimeOnly 'org.postgresql:postgresql'
implementation 'org.springframework.boot:spring-boot-starter-flyway'
implementation 'org.flywaydb:flyway-database-postgresql'

// Expression evaluation — removed (evaluation handled by Compliance Service)
// implementation 'org.apache.johnzon:johnzon-jsonlogic:2.0.2'

// Observability
implementation 'io.micrometer:micrometer-registry-prometheus'

// Testing
testImplementation 'org.springframework.boot:spring-boot-starter-test'
testImplementation 'org.springframework.boot:spring-boot-starter-webmvc-test'   // @WebMvcTest
testImplementation 'com.h2database:h2'                         // In-memory DB for integration tests
testImplementation 'org.awaitility:awaitility'                 // Async test assertions
testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
```


---

## 3. Package Structure

```
src/main/java/org/openphc/cce/intelligence/
├── IntelligenceServiceApplication.java           # @SpringBootApplication
├── config/
│   ├── KafkaConsumerConfig.java                   # Consumer factory, error handler, DLQ
│   ├── WebClientConfig.java                       # WebClient for webhook delivery
│   ├── IntelligenceProperties.java                # @ConfigurationProperties for webhook settings
│   ├── AsyncConfig.java                           # @EnableAsync for audit writes
│   └── MetricsConfig.java                         # Custom Gauge metrics (active destinations)
├── domain/
│   ├── entity/
│   │   ├── IntelligenceDelivery.java                       # Delivery lifecycle per (intelligence_event × adaptor)
│   │   ├── ReceiverAdaptor.java                   # Registered webhook endpoint
│   │   ├── DestinationAdaptorMapping.java         # 1:1 routing map (destination → adaptor)
│   │   └── IntelligenceDeliveryAuditLog.java                  # Audit trail entry
│   ├── enums/
│   │   ├── IntelligenceDeliveryStatus.java                 # PENDING, EXECUTING, DELIVERED, FAILED, CANCELLED
│   │   ├── ActionType.java                        # CommunicationRequest, Task, ServiceRequest
│   │   └── IntelligenceSeverity.java              # LOW, MEDIUM, HIGH, CRITICAL
│   └── repository/
│       ├── IntelligenceDeliveryRepository.java
│       ├── ReceiverAdaptorRepository.java
│       ├── DestinationAdaptorMappingRepository.java
│       └── IntelligenceDeliveryAuditLogRepository.java
├── engine/
│   ├── IntelligenceEngine.java                    # Core orchestrator — trigger → build payload → route → deliver
│   ├── FhirPayloadBuilder.java                    # Builds FHIR CommunicationRequest / Task; passes through ServiceRequest payload
│   ├── DestinationRouter.java                     # Resolve destination → ReceiverAdaptor via destination_adaptor_mapping
│   └── ActionDispatcher.java                      # Webhook delivery to mapped adaptor
├── kafka/
│   ├── config/                                    # Consumer factory, topic bindings
│   ├── consumer/
│   │   └── IntelligenceTriggerConsumer.java       # @KafkaListener for cce.intelligence.triggers
│   └── model/
│       └── IntelligenceTriggerEvent.java          # Inbound Kafka message record
├── service/
│   ├── IntelligenceDeliveryService.java                    # Intelligence delivery lifecycle management
│   ├── ReceiverAdaptorService.java                # Adaptor registration and lookup
│   ├── DestinationAdaptorMappingService.java      # Destination mapping management
│   └── IntelligenceDeliveryAuditService.java                  # @Async audit logging
├── webhook/
│   └── WebhookDeliveryClient.java                 # WebClient-based HTTP POST to adaptor endpoint
└── web/
    ├── controller/
    │   ├── IntelligenceDeliveryController.java
    │   ├── ReceiverAdaptorController.java
    │   └── DestinationAdaptorMappingController.java
    ├── dto/
    │   ├── IntelligenceDeliveryDto.java
    │   ├── ReceiverAdaptorDto.java
    │   ├── DestinationAdaptorMappingDto.java
    │   └── DtoMapper.java
    └── GlobalExceptionHandler.java

src/main/resources/
├── application.yml
├── application-docker.yml
└── db/migration/
    └── V1__create_intelligence_tables.sql

src/test/java/org/openphc/cce/intelligence/           # Unit tests
src/integrationTest/java/org/openphc/cce/intelligence/ # Integration tests
```

**Total:** ~44 source files across 10 packages.

---

## 4. Core Pipeline — IntelligenceEngine

The `IntelligenceEngine` is the central orchestrator. The pipeline is deliberately simple — the Compliance Service has already evaluated *when* and *what* to act on, and the trigger event carries all metadata. This service only handles *where* (routing) and *how* (FHIR payload + webhook delivery), with **zero Compliance table reads** on the hot path.

```mermaid
flowchart TD
    START["IntelligenceTriggerEvent received<br/>from cce.intelligence.triggers"] --> S1

    S1["Step 1: Idempotency Check<br/>(intelligenceEventId + mapping already delivered?)"]
    S1 -->|"Already delivered"| DUP["Return early — no-op"]
    S1 -->|"New"| S2

    S2["Step 2: Resolve Destination<br/>(intelligenceDestination)<br/>→ destination_adaptor_mapping → ReceiverAdaptor"] --> S3

    S3["Step 3: Create IntelligenceDelivery — PENDING<br/>→ Build FHIR Payload<br/>→ Dispatch Webhook<br/>→ Track Outcome"]
    S3 --> S4

    S4{"Delivery Result"}
    S4 -->|"Success"| DELIVERED["IntelligenceDelivery → DELIVERED"]
    S4 -->|"Failure"| RETRY{"Retries remaining?"}
    RETRY -->|"Yes"| S3
    RETRY -->|"No"| FAILED["IntelligenceDelivery → FAILED"]
```

### 4.1 Data Flow: Trigger Event → FHIR Payload

The trigger event is **self-contained** — all fields needed for routing and FHIR payload construction are carried directly in the event. No Compliance table lookups required.

```
IntelligenceTriggerEvent
  ├── actionType ───────────► FHIR kind (CommunicationRequest / Task / ServiceRequest) — stored directly as ActionType
  ├── severity ─────────────► FHIR priority mapping + extension
  ├── intelligenceDestination ► Routing lookup (destination_adaptor_mapping) + FHIR extension (cce-destination)
  ├── subject ──────────────► FHIR subject (type Patient, by identifier)
  ├── protocolCanonical ────► CommunicationRequest about[] (PlanDefinition, by identifier)
  ├── eventPayload ─────────► CommunicationRequest about[] (<resourceType>/<id> of the resource that completed the step)
  ├── actionId ─────────────► FHIR extension (cce-protocol-step-id)
  ├── intelligenceActionId ─► FHIR extension (cce-intelligence-action-id)
  ├── title ────────────────► payload.contentString / description (else a generated summary)
  ├── category ─────────────► CommunicationRequest category (HL7 communication-category; notification when absent)
  ├── participantTypes ─────► CommunicationRequest recipient = the subject patient, when it includes "patient"
  ├── triggerReason ────────► reasonCode (completion / overdue / missed / order_violation)
  ├── stepStatus ───────────► FHIR extension (cce-step-status)
  ├── slaStatus ────────────► FHIR extension (cce-sla-status)
  ├── (build time) ─────────► FHIR authoredOn (UTC, seconds and milliseconds always present)
  ├── eventPayload ─────────► If present AND actionType=ServiceRequest → passed through as-is (original FHIR payload from Compliance Service)
  ├── intelligenceEventId ───────► intelligence_delivery.intelligence_event_id (traceability)
  └── actionDefinitionId ──► intelligence_delivery.action_definition_id (traceability)
```

### 4.2 FHIR Payload Generation

The `FhirPayloadBuilder` constructs **FHIR R4-compliant payloads** directly from the trigger event fields. All structured data the receiver needs is in standard FHIR fields and CCE extensions. A default human-readable summary is generated for `payload.contentString` / `description`.

#### ActionType

The trigger event's `actionType` carries the FHIR `ActivityDefinition.kind` value (`CommunicationRequest`, `Task`, `ServiceRequest`). This value is stored directly as the `intelligence_delivery.action_type` — no secondary mapping is applied.

| `actionType` Value | FHIR Payload Resource | Description |
|---|---|---|
| `CommunicationRequest` | `CommunicationRequest` | Alert, reminder, or notification |
| `Task` | `Task` | Cross-system task creation |
| `ServiceRequest` (with `eventPayload`) | **Passthrough** — original `eventPayload` from Compliance Service | Referral or lab order |
| `ServiceRequest` (without `eventPayload`) | `ServiceRequest` (built by FhirPayloadBuilder) | Referral or lab order |

The `actionType` is used in the Task `code` coding, the generated `contentString` summary, and the REST API response. The CommunicationRequest `category` is the action's communication category instead (see below).

#### Payload Resource Types

| Action Type | FHIR Resource | Rationale |
|---|---|---|
| `CommunicationRequest` | `CommunicationRequest` | Standard FHIR resource for "send this message" semantics |
| `Task` | `Task` | Standard FHIR resource for "perform this action" semantics |
| `ServiceRequest` | Passthrough / `ServiceRequest` | When `eventPayload` is present, the original FHIR payload from the Compliance Service is passed through as-is. Otherwise a `ServiceRequest` resource is built by `FhirPayloadBuilder`. |

#### CommunicationRequest Payload

An overdue alert from the Step SLA service:

```json
{
  "resourceType": "CommunicationRequest",
  "status": "active",
  "priority": "urgent",
  "identifier": [{ "system": "http://openphc.org/fhir/intelligence-delivery-id", "value": "<delivery id>" }],
  "category": [{ "coding": [{ "system": "http://terminology.hl7.org/CodeSystem/communication-category",
                              "code": "reminder", "display": "Reminder" }] }],
  "subject": { "type": "Patient",
               "identifier": { "system": "http://openphc.org/fhir/patient-upid", "value": "patient-001" } },
  "about": [
    { "type": "PlanDefinition",
      "identifier": { "system": "http://openphc.org/fhir/protocol-canonical",
                      "value": "http://example.org/PlanDefinition/chronic-care|1.0.0" } }
  ],
  "payload": [{ "contentString": "Follow-up visit overdue: contact the patient" }],
  "reasonCode": [{ "coding": [{ "system": "http://openphc.org/fhir/CodeSystem/cce-trigger-reason",
                                "code": "overdue", "display": "Overdue" }] }],
  "recipient": [{ "type": "Patient",
                  "identifier": { "system": "http://openphc.org/fhir/patient-upid", "value": "patient-001" } }],
  "authoredOn": "2026-11-03T05:18:20.000Z",
  "extension": [
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-severity", "valueCode": "high" },
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-intelligence-event-id", "valueId": "<intelligence_event_log id>" },
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-step-status", "valueCode": "not-started" },
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-sla-status", "valueCode": "overdue" },
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-protocol-step-id", "valueString": "follow-up-visit" },
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-intelligence-action-id", "valueString": "follow-up-visit-overdue-alert" },
    { "url": "http://openphc.org/fhir/StructureDefinition/cce-destination", "valueString": "care-team" }
  ]
}
```

`recipient` is who the message is for. It is set only when the intelligence action declares
`participant.type = patient`, and is then the subject patient. A practitioner or organization recipient
depends on the patient (e.g. their own clinic), so CCE leaves it out and the receiving system resolves it.
The routing destination is not a recipient: it travels as the `cce-destination` extension.

`category` is the kind of communication — `alert`, `notification`, `reminder` or `instruction` in the HL7
`communication-category` CodeSystem — as the intelligence action declares it with its `code` in the
PlanDefinition; `notification` when it declares none.

`about` holds the protocol, as a logical reference (by identifier): a canonical is not a resource
id, so `PlanDefinition/<canonical>` would not be a valid literal reference. The step and the intelligence
action are elements of that PlanDefinition, not resources, so they are carried as the
`cce-protocol-step-id` and `cce-intelligence-action-id` extensions rather than as references.

When an event completed the step, `about` also holds that event's resource as a literal reference,
`{"reference": "<resourceType>/<id>"}` (e.g. `ServiceRequest/ref-0042` for a referral), so the receiver can act
on it: answer it, book against it, or look it up in the system it came from. It is left out when nothing
arrived (an overdue step) and when the resource has no valid FHIR resource type and id (letters, digits, `-`
and `.`, at most 64), so an invalid reference is never sent. The overdue example above therefore has only
the protocol.

#### Task Payload

```json
{
  "resourceType": "Task",
  "status": "requested",
  "intent": "order",
  "priority": "urgent",
  "identifier": [{ "system": "http://openphc.org/fhir/intelligence-delivery-id", "value": "<delivery id>" }],
  "code": { "coding": [{ "system": "http://openphc.org/fhir/CodeSystem/cce-action-type", "code": "Task", "display": "Task" }] },
  "for": { "type": "Patient", "identifier": { "system": "http://openphc.org/fhir/patient-upid", "value": "patient-001" } },
  "description": "Follow-up visit overdue: contact the patient",
  "reasonCode": { "coding": [{ "system": "http://openphc.org/fhir/CodeSystem/cce-trigger-reason", "code": "overdue", "display": "Overdue" }] },
  "authoredOn": "2026-11-03T05:18:20.000Z",
  "extension": [ "…the same extensions as CommunicationRequest…" ]
}
```

`Task.reasonCode` is `0..1` (one CodeableConcept), where `CommunicationRequest.reasonCode` is `0..*`.
The Task has no `focus`: `Task.focus` is the resource the task acts on, and an intelligence action is an
element of the PlanDefinition, not a resource. The step and the action are the same extensions as on
the CommunicationRequest.

#### FHIR Field Mapping

| FHIR Field | CommunicationRequest | Task | Source |
|---|---|---|---|
| `identifier` | Intelligence delivery ID | Intelligence delivery ID | `intelligence_delivery.id` |
| `status` | `active` | `requested` | Fixed per resource type |
| `priority` | Mapped from severity | Mapped from severity | `trigger.severity` |
| `category` / `code` | Communication category (HL7; `notification` when absent) | Action type coding | `trigger.category` / `trigger.actionType` |
| `subject` / `for` | Patient UPID (`type` Patient) | Patient UPID (`type` Patient) | `trigger.subject` |
| `about` | The protocol, by identifier; then the resource that completed the step, if any (`<resourceType>/<id>`) | — | `trigger.protocolCanonical`, `trigger.eventPayload` |
| `payload.contentString` / `description` | The action's title, else a generated summary | Same | `trigger.title` |
| `reasonCode` | Why it fired (array) | Why it fired (single) | `trigger.triggerReason` |
| `recipient` | The subject patient, when the action declares a patient participant; else left out | — | `trigger.participantTypes`, `trigger.subject` |
| `authoredOn` | Build time (UTC, milliseconds) | Build time (UTC, milliseconds) | `FhirPayloadBuilder` |
| `extension` | Severity, event id, step status, SLA status, step id, intelligence action id, destination | Same | Trigger event fields |

Fields a trigger does not carry are left out — an untitled action gets the generated summary, a trigger
without `triggerReason` gets no `reasonCode`, one without a patient participant gets no `recipient` — and an extension with no
value is never written: FHIR forbids an element with neither a value nor children.

#### Severity → FHIR Priority Mapping

| CCE Severity | FHIR `priority` |
|---|---|
| `LOW` | `routine` |
| `MEDIUM` | `urgent` |
| `HIGH` | `urgent` |
| `CRITICAL` | `asap` |

---

## 5. Destination Routing

### 5.1 One-to-One Routing Model

The Intelligence Service uses a simple **destination-adaptor mapping** model: each intelligence destination maps to exactly one Receiver Adaptor. The `destination` column is unique — ensuring a single, deterministic delivery target per destination name. This eliminates fan-out complexity, wildcard resolution, and deduplication logic.

```mermaid
erDiagram
    RECEIVER_ADAPTOR ||--o{ DESTINATION_ADAPTOR_MAPPING : "mapped via"
    DESTINATION_ADAPTOR_MAPPING ||--o{ INTELLIGENCE_DELIVERY : "routes to"

    DESTINATION_ADAPTOR_MAPPING {
        uuid id PK
        varchar destination UK
        uuid receiver_adaptor_id FK
        varchar status
    }

    RECEIVER_ADAPTOR {
        uuid id PK
        varchar name
        jsonb definition
    }

    INTELLIGENCE_DELIVERY {
        uuid id PK
        uuid intelligence_event_id
        uuid destination_adaptor_mapping_id FK
        varchar status
    }
```

### 5.2 Routing Flow

```mermaid
flowchart TD
    ACTION["Intelligence Trigger Received<br/>intelligenceDestination = 'supervisor'"] --> LOOKUP["Query destination_adaptor_mapping<br/>WHERE destination = 'supervisor'<br/>AND status = 'ACTIVE'"]
    LOOKUP --> JOIN["JOIN receiver_adaptor<br/>WHERE ra.status = 'ACTIVE'"]
    JOIN --> RESULT{"Mapping found?"}
    RESULT -->|"No"| FAIL["IntelligenceDelivery → FAILED<br/>'No active mapping for destination'"]
    RESULT -->|"Found"| DELIVER["Create IntelligenceDelivery<br/>→ Build FHIR Payload<br/>→ Dispatch to Receiver Adaptor"]
```

### 5.3 Example: Destination-Adaptor Mappings

| Destination | Receiver Adaptor | Purpose |
|---|---|---|
| `supervisor` | CHW Team Lead SMS Gateway | Supervisor escalations delivered via SMS |
| `patient-reminder` | WhatsApp Bot Adaptor | Patient reminders via WhatsApp |
| `lab-coordinator` | Lab Coordinator Dashboard | Lab coordination tasks to dashboard |
| `district-health-office` | District Health Office API | District-level alerts |
| `chw-alert` | Kigali South SMS Gateway | CHW field notifications |

> **Simplicity:** Each destination resolves to exactly one adaptor. The Compliance Service controls *which* destination to target via the `intelligenceDestination` field in the trigger event — different PlanDefinition actions can specify different destinations.

---

## 6. State Machines

### 6.1 Intelligence Delivery

```mermaid
stateDiagram-v2
    [*] --> PENDING : Created by engine
    PENDING --> EXECUTING : Dispatched to adaptor
    PENDING --> CANCELLED : Cancelled via API
    EXECUTING --> DELIVERED : HTTP 2xx received
    EXECUTING --> FAILED : Max retries exceeded or non-retryable error
    EXECUTING --> FAILED : Abandoned (stale-delivery sweep)
    PENDING --> FAILED : Abandoned (stale-delivery sweep)
    FAILED --> CANCELLED : Cancelled via API
    DELIVERED --> [*]
    CANCELLED --> [*]
```

**Status transitions:**

| From | To | Trigger |
|---|---|---|
| `PENDING` | `EXECUTING` | Webhook dispatch initiated |
| `PENDING` | `CANCELLED` | Manual cancellation via REST API |
| `EXECUTING` | `DELIVERED` | HTTP 2xx response from adaptor |
| `EXECUTING` | `FAILED` | Non-retryable answer (3xx or 4xx) or max retries exceeded (5xx/408/429/timeout) |
| `PENDING` / `EXECUTING` | `FAILED` | Left unfinished longer than `cce.intelligence.delivery.stale-after-minutes` (service stopped or failed mid-delivery); closed by `StaleDeliveryReaper` with `delivery_result.abandoned = true`, not resent |
| `FAILED` | `CANCELLED` | Manual cancellation via REST API |

Terminal states: `DELIVERED`, `CANCELLED` (and `FAILED`, unless cancelled by hand). Nothing stays `PENDING`/`EXECUTING` longer than the stale limit.

The dispatcher records an outcome only while the delivery is still `EXECUTING`. If the sweep closed it first (and maybe someone cancelled it), the late outcome is logged and dropped. The closed state stays, with no second audit event.

### 6.2 Idempotency

- **Per-intelligence_event:** `(intelligence_event_id, destination_adaptor_mapping_id)` unique constraint on `intelligence_delivery` prevents duplicate processing for the same intelligence event + adaptor combination.
- **Cross-trigger:** If the Compliance Service publishes duplicate trigger events for the same `intelligence_event_log` record, the Intelligence Service's idempotency guard ensures the adaptor gets exactly one `intelligence_delivery`.
- **Per-destination:** Each destination maps to exactly one adaptor, so each intelligence event produces at most one delivery per destination.

---

## 7. Security

- **Authentication & Authorization:** Handled by the **CCE API Gateway**. This service does not implement security directly — all requests arrive pre-authenticated.
- **Webhook credentials:** Stored in `receiver_adaptor.config` JSONB (separate from the FHIR Endpoint in `definition`). The **external Receiver Adaptor operator** generates and manages their own auth credentials (API keys, bearer tokens, mTLS certs). A CCE admin registers the adaptor via `POST /v1/receiver-adaptors`, placing the operator-provided credentials into `config`. The `WebhookDeliveryClient` reads `authHeader` + `authValue` at dispatch time and injects them into the outbound HTTP request. The Intelligence Service never *issues* tokens — it only *stores and presents* credentials that the receiving system expects.
- **Credential protection:** `authValue` in `receiver_adaptor.config` should be encrypted at rest in production (e.g., via PostgreSQL pgcrypto or application-level encryption). Credentials are **never logged** — the `WebhookDeliveryClient` masks them in all log output. `authValue` is **never returned** in REST API responses — DTOs mask it (e.g., `sk-***123`).
- **Webhook request signing (HMAC):** Each Receiver Adaptor can configure a `webhookSecret` in `config`. When present, the `WebhookDeliveryClient` computes `HMAC-SHA256(webhookSecret, requestBody)` and sends it as the `X-CCE-Signature-256` header. The receiving system verifies the signature to ensure the request is authentically from the CCE platform. This prevents spoofing — critical for healthcare delivery endpoints.
- Actuator endpoints are publicly accessible for health checks and monitoring.

---

## 8. Observability

### 8.1 Metrics

| Metric | Type | Tags | Description |
|---|---|---|---|
| `cce.intelligence.triggers.received` | Counter | `trigger_type` | Triggers received from Kafka |
| `cce.intelligence.deliveries.dispatched` | Counter | `action_type`, `severity` | Deliveries dispatched to adaptors |
| `cce.intelligence.deliveries.delivered` | Counter | `action_type` | Successful deliveries |
| `cce.intelligence.deliveries.failed` | Counter | `action_type` | Failed deliveries |
| `cce.intelligence.webhook.duration` | Timer | `adaptor_name` | Webhook response time |
| `cce.intelligence.consumer.errors` | Counter | — | Consumer processing errors |
| `cce.intelligence.destinations.active` | Gauge | — | Active destination-adaptor mappings |

### 8.2 Logging & Tracing

- **Format:** `timestamp [thread] [correlationId] level logger - message`
- **MDC fields:** `correlationId`, `intelligenceEventId`, `intelligenceDeliveryId`, `subject`, `protocolCanonical`
- **Tracing:** OpenTelemetry (OTLP), correlation propagated via trigger event metadata
- **Health:** `/actuator/health` (liveness + readiness), `/actuator/prometheus`

---

## 9. Error Handling

### 9.1 REST API

| Error Type | HTTP Status |
|---|---|
| Resource not found | 404 |
| Invalid input | 400 |
| State conflict | 409 |
| Invalid state transition | 422 |
| Internal error | 500 |

### 9.2 Kafka Consumer

- **Consumer errors:** Exception propagates to `DefaultErrorHandler` → retries with 1-second fixed backoff (up to 3 attempts) → routes to DLQ topic (`cce.intelligence.triggers.dlq`)
- **Deserialization errors:** `ErrorHandlingDeserializer` wraps errors gracefully, routes to DLQ

### 9.3 Webhook Delivery

| Response | Behavior |
|---|---|
| HTTP 2xx | Success → `DELIVERED`. The response body is not read |
| HTTP 3xx | Non-retryable failure → `FAILED` immediately. Redirects are not followed; the status and `Location` are recorded |
| HTTP 4xx (except 408, 429) | Non-retryable failure → `FAILED` immediately |
| HTTP 5xx / 408 / 429 / timeout / connection error | Retryable → up to `cce.intelligence.webhook.retry-attempts` calls in total (default: 3) with fixed delay, then `FAILED` |

Every `FAILED` delivery records the receiver's last status and answer (or the transport error) in `delivery_result`. A delivery whose dispatch never finished (service restart mid-delivery) is closed as `FAILED` by the stale-delivery sweep.

---

## 10. Scaling

| Dimension | Strategy |
|---|---|
| **Horizontal** | Kafka consumer group enables multi-instance; partition assignment is automatic (25 partitions) |
| **Database** | Connection pool per instance (10 max) |
| **Kafka** | 3 concurrent listener threads per instance |
| **API** | Stateless — any instance serves any request |
| **Fan-out** | Each destination maps to one adaptor; webhook delivery via WebClient's non-blocking I/O |
| **Data retention** | `intelligence_delivery` and `intelligence_delivery_audit_log` are high-growth tables. Partition by `created_at` using `pg_partman` or native PostgreSQL range partitioning. Archive partitions older than the configured retention period (default: 90 days) to cold storage. Regulatory retention requirements may extend this — consult compliance policy |
