# UnifiedPush gateway

An external XMPP component (XEP-0114) that turns XEP-0357 notifications of an XMPP server into UnifiedPush messages.
It is optional: without it JabberX keeps its own connection to the server and gets messages instantly.

It forwards no text, sender or address, only an empty encrypted "wake up", and stores nothing.

## Setup

1. Add the component to the XMPP server. Prosody:

   ```lua
   modules_enabled = { --[[ … ]] "cloud_notify"; "smacks"; "mam" }

   Component "push.example.org"
     component_secret = "a long random string"
   ```

   Any server with XEP-0357 and external components (ejabberd, Openfire) should do, but only Prosody has been tested.
   The component must be listed among the services of the server (Prosody does this for its subdomains; otherwise use `disco_items`).
   It needs no DNS record as long as only this server uses it.

2. Run the gateway next to the server:

   ```sh
   docker build -t jabberx-push .
   docker run -d --restart unless-stopped --network host --name jabberx-push \
     -e COMPONENT_JID=push.example.org -e COMPONENT_SECRET='a long random string' \
     -e ALLOWED_DOMAINS=example.org jabberx-push
   ```

3. On the phone install a UnifiedPush distributor, for example ntfy, and choose it in
   Settings → Notifications → Delivery.

| Variable | Meaning |
|---|---|
| `COMPONENT_JID`, `COMPONENT_SECRET` | required, the same as on the server |
| `XMPP_HOST`, `XMPP_PORT` | `127.0.0.1`, `5347` |
| `ALLOWED_DOMAINS` | domains that may use the gateway, separated by spaces; required, unless `ALLOW_ALL_DOMAINS=1` lets any server use it |
| `ALLOW_PRIVATE=1` | allow plain HTTP and addresses of the local network, for a push server at home, and ports other than 443. Off by default, so that the gateway cannot be used to reach internal services |

Tests: `docker run --rm jabberx-push python3 -m unittest test_gateway`
