# Declaring a notification channel

A channel is where a notification is delivered: the in-app inbox, e-mail, a host application. This page is the how-to; the design and its
invariants are in [design.md](design.md).

## 1. Implement the contract

Depend on `agentos-sdk` and implement `NotificationChannel`. In the service, make it a Spring `@Component`; in a plugin, annotate it with PF4J
`@Extension` (see [the plugin system](../plugin-system.md)). The registry merges both sources at startup; a duplicate channel id stops the startup.

```kotlin
@Extension
class SmtpChannel : NotificationChannel {
    override val descriptor =
        NotificationChannelDescriptor(
            id = NotificationChannelId("smtp"),
            title = "E-mail",
            description = "Sends a mail to the recipient.",
            configurationSchema = objectMapper.readTree(SCHEMA),
        )

    override fun availability(configuration: JsonNode?) = ...

    override fun send(request: NotificationDeliveryRequest, configuration: JsonNode?) = ...
}
```

## 2. Describe the configuration with a schema

The schema is what the administration screen turns into a form, and what the service validates a submission against. It is a **subset** of
JSON Schema, checked at startup (the startup fails, naming the channel and the property, when you use more):

- a flat `type: object` with `properties` and `required`;
- per property: `type` (`string`, `number`, `integer`, `boolean`), `title`, `description`, `enum`, `format`, `default`, and for strings
  `minLength`, `maxLength`, `pattern`, for numbers `minimum`, `maximum`;
- `writeOnly: true` marks a **secret**. A secret must be a string and cannot have a `default`.

No nested object, no array.

```json
{
  "type": "object",
  "required": ["host", "password"],
  "properties": {
    "host": { "type": "string", "title": "Host", "maxLength": 255 },
    "port": { "type": "integer", "title": "Port", "minimum": 1, "maximum": 65535, "default": 587 },
    "password": { "type": "string", "title": "Password", "writeOnly": true }
  }
}
```

A channel with no schema has nothing to configure (the in-app channel).

## 3. `availability(configuration)`

Called with the configuration the administrator stored (decrypted), or `null` when there is none. Answer `AVAILABLE`, `NOT_CONFIGURED` or
`INVALID_CONFIGURATION`, with an optional **safe** reason code. Never throw (a throw is read as `INVALID_CONFIGURATION`), and never put a
configuration value in the reason code.

The service already answers `NOT_CONFIGURED` itself, without calling you, when a `required` field of your schema has no value: you only
need to check what the schema cannot say (for example that the server answers).

## 4. `send(request, configuration)`

Called only when the channel is enabled, available, and the type and the user's choices allow it. `configuration` is the stored one. Return
`ACCEPTED`, `RETRYABLE_FAILURE` or `PERMANENT_FAILURE` with a safe reason code. **Never log the configuration**, and never put a value or an
exception message in a reason code: the service logs only the class of an exception you throw.

## What the service guarantees

- A channel an administrator disabled, or that is not configured, is never called and is hidden from users.
- A secret never leaves the service: not in an API response, an error or a log line.
- Changing the configuration applies to the next delivery, with no restart.
