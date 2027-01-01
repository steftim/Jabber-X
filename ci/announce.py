#!/usr/bin/env python3
"""Tells an XMPP room about a release: announce.py v1.2.3 URL < description

XMPP_JID, XMPP_PASSWORD and XMPP_ROOM come from the environment. Logs of the repository are public,
so no address may be printed, not even as a part of an error.
"""
import asyncio
import logging
import os
import sys

import slixmpp
from slixmpp.exceptions import IqError, IqTimeout, PresenceError

NICK = "JabberX releases"
MAX_CHANGES = 25
TIMEOUT = 60


class Failure(Exception):
    pass


def text(tag, url, notes):
    changes = [line[2:].strip() for line in notes.split("## SHA-256")[0].splitlines() if line.startswith("- ")]
    lines = [f"JabberX {tag.removeprefix('v')} is out"]
    lines += [f"• {change}" for change in changes[:MAX_CHANGES]]
    if len(changes) > MAX_CHANGES:
        lines.append(f"… and {len(changes) - MAX_CHANGES} more")
    return "\n".join([*lines, url])


async def announce(jid, password, room, body):
    loop = asyncio.get_running_loop()
    ready, sent = loop.create_future(), loop.create_future()

    def finish(future, failure=None):
        if not future.done():
            future.set_exception(Failure(failure)) if failure else future.set_result(None)

    client = slixmpp.ClientXMPP(jid, password)
    client.register_plugin("xep_0045")
    client.add_event_handler("session_start", lambda _: finish(ready))
    client.add_event_handler("failed_all_auth", lambda _: finish(ready, "the server refused the address or the password"))
    client.add_event_handler("ssl_invalid_chain", lambda _: finish(ready, "the certificate of the server is not valid"))
    client.add_event_handler("connection_failed", lambda _: print("No connection yet, trying again"))

    message = client.make_message(mto=room, mbody=body, mtype="groupchat")
    message["id"] = client.new_id()

    def on_message(m):
        if m["id"] == message["id"] and m["from"].bare == room:
            finish(sent, f"the room refused the message: {m['error']['condition']}" if m["type"] == "error" else None)

    client.add_event_handler("groupchat_message", on_message)
    client.add_event_handler("message_error", on_message)
    try:
        client.connect()
        await ready
        client.send_presence()
        muc = client.plugin["xep_0045"]
        try:
            joined = await muc.join_muc_wait(slixmpp.JID(room), NICK, maxstanzas=0, timeout=30)
        except PresenceError as e:
            raise Failure(f"the room can't be entered: {e.condition}") from None
        except (asyncio.TimeoutError, IqError, IqTimeout):
            raise Failure("the room doesn't answer") from None
        if 201 in joined[0]["muc"]["status_codes"]:
            # Joining a missing room creates it; leaving removes it again
            raise Failure("there is no such room")
        message.send()
        await sent
    finally:
        await client.disconnect(wait=2)


def main():
    logging.disable(logging.CRITICAL)  # The library writes addresses to its log
    jid, password, room = (os.environ.get(name, "").strip() for name in ("XMPP_JID", "XMPP_PASSWORD", "XMPP_ROOM"))
    if not (jid and password and room):
        print("XMPP_JID, XMPP_PASSWORD and XMPP_ROOM are not set, nothing to do")
        return 0
    tag, url = sys.argv[1:]
    try:
        room = slixmpp.JID(room).bare
        asyncio.run(asyncio.wait_for(announce(jid, password, room, text(tag, url, sys.stdin.read())), TIMEOUT))
    except Failure as e:
        problem = str(e)
    except asyncio.TimeoutError:
        problem = "no answer in time"
    except Exception as e:  # The text of an unknown error may contain an address
        problem = type(e).__name__
    else:
        print("The room knows about the release")
        return 0
    print(f"::warning::The release was not announced: {problem}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
