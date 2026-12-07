# Administering notifications

What a super-admin can decide about notifications for the whole instance, and what users then see. The design and its invariants are in
[design.md](design.md).

## Where

**Administration, Notifications** (`/agentos/admin/notifications`). Only a super-admin reaches it: the server answers `403` to anyone else, on every
route (`/api/admin/notifications/...`).

A new instance needs no setup: every registered channel is on (so the in-app inbox works) and every type is on with the defaults of its
category. Nothing is stored until an administrator changes something.

## Channels

Each registered channel is listed with its title and a one-sentence description. The in-app channel is titled **In-app**: it always
reaches the inbox, and may also be shown in the Companion and as a device alert. The status is **not shown as a badge**: a channel that
cannot deliver shows a sentence instead ("Not sent and hidden from user preferences while ..."). The statuses behind those sentences:

| Status | Meaning |
|---|---|
| Available | It can deliver. |
| Disabled | An administrator turned it off (or it is no longer registered). |
| Not configured | A required field of its configuration is missing, or the channel itself reports it is not configured. |
| Invalid configuration | The channel reports its configuration is invalid, or its check failed. |

A channel that is not available is **never attempted and is hidden from the preferences of users**; this is not an error. Turning a channel
off hides its column in the preferences of every user and stops its deliveries at the next publication. Inbox entries already delivered stay
readable.

### Configuring a channel

A channel that declares a configuration schema gets a form generated from it. Rules the form follows:

- A **secret** (a property marked `writeOnly`) is a password input that always starts empty. The screen only says whether a value is stored.
  Leave it empty to keep the stored value; tick **Clear the stored ...** to remove it. A secret is never shown again, and never appears in
  any response, error or log line.
- An invalid value is refused with one message per field (built from the schema, never from what you typed). Nothing is saved then.
- A missing required field is not an error: the channel simply stays **Not configured** until it is filled.

## Notification types

Each type is listed under its category, with an **Enabled** switch and, for each channel it may use, a **default**:

- **Enabled off**: the type is not sent and is hidden from the preferences of users. A notification published meanwhile is not delivered, and
  is not replayed when you turn the type back on. The choices users had made are kept and apply again.
- **Default** On/Off switch: what applies to a user who made no choice for this type on this channel. Until you change it, it shows the
  default of the category (On for every built-in type). Once you set it, it applies to every user who has not made their own choice, new
  users included. A user who made their own choice is not affected.

## What users see

A user's preferences and the notification catalog list only the types that are enabled and the channels that are available. A user cannot
save a choice for a type that is disabled or a channel that is not available (the server refuses it).

Disabling a type that the Companion shows (a question, a confirmation, the end of a run, an error, a mention) removes it from the inbox
**and** from the Companion for everyone: the Companion and the browser pop-up only show what the in-app inbox received. The "Alerts on
this device" toggle of a user is that user's own device setting (it mutes the browser pop-ups of one browser), not an instance setting.

## Audit

Every change is logged by the service (`NotificationAdminService`): who (the admin's external id), which channel or type, the enabled state
before and after, and the **names** of the configuration fields that changed (a secret is flagged as such). A value is never logged. The
stored settings also carry the time and the author of the last change (`modifiedAt`, `modifiedBy`). If two administrators save the same channel or type at the same time, the last save is kept.

## Delegated mode

When a host application delivers notifications, disable the local channels you do not want (for example e-mail) and enable the host channel.
The catalog and the preferences stay owned by AgentOS.
