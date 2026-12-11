<p>
  <img src="AtlinGuard-logo-inline.svg" alt="AtlinGuard" width="300">
</p>

# Account/HWID history for L2J GameServers

This guide is for whoever maintains the L2J GameServer source. The integration tells [AtlinGuard](https://atlinguard.com) which account logged in, on which connection, after the LoginServer accepts the account. AtlinGuard already knows which machine is behind each connection, so it can record the account with its machine. Optionally, it also hands the HWID of that connection back to the GameServer, for servers whose own rules (offline farm slots, event entry, etc) read a HWID field of the game client.

It never decides a login, and the GameServer keeps working normally when it is disabled, unconfigured, or when AtlinGuard is unreachable. The integration does not touch any packet. The game client sends nothing new to the GameServer.

## Installation

Copy `AtlinGuardHwid.java` (Java 8 or later, no dependencies) into the GameServer source under the `com.atlinguard.integration` package. To use another package, change its `package` line.

## Integration

There are two insertions in the source, plus a third change when the GameServer wants the HWID. The examples below come from tested integrations in aCis (Interlude) and L2JMobius (High Five, Classic and Essence). In other forks the class and method names change, but the insertion points are equivalent.

### 1. Start the adapter

In the `GameServer` class, right after the game listener opens:

```java
com.atlinguard.integration.AtlinGuardHwid.start();
```

- aCis: after `_selectorThread.start();`.
- Mobius: after `new ConnectionManager<>(...)` and before `LoginServerThread.getInstance().start();`.

### 2. Report the accepted login

In L2J, the `AuthLogin` packet does not authenticate anyone yet: the GameServer asks the LoginServer, and the answer arrives in `LoginServerThread`. Report the login there, right after the account is accepted and bound to the connection.

aCis, in `LoginServerThread`, right after `client.setState(GameClientState.AUTHED);`:

```java
com.atlinguard.integration.AtlinGuardHwid.authenticated(
    client.getAccountName(),
    new java.net.InetSocketAddress(client.getConnection().getInetAddress(), client.getConnection().getPort()));
```

Mobius, in `LoginServerThread`, right after `wcToRemove.gameClient.setSessionId(wcToRemove.sessionKey);`:

```java
com.atlinguard.integration.AtlinGuardHwid.authenticated(
    wcToRemove.account,
    wcToRemove.gameClient.getConnection().getRemoteSocketAddress());
```

In Mobius, the connection uses an `AsynchronousSocketChannel` and does not expose the address with its port. Add this method to the `Connection` class (`org.l2jmobius.commons.network`), with `import java.net.SocketAddress;`:

```java
/**
 * Retrieves the full remote socket address, including the source port.
 * @return The remote address of the channel, or null if the channel cannot report it.
 */
public SocketAddress getRemoteSocketAddress()
{
    try
    {
        return _channel.getRemoteAddress();
    }
    catch (IOException e)
    {
        return null;
    }
}
```

The address must be the remote IP and port of the connection the GameServer accepted. Players reach the GameServer through AtlinGateway, so they all show the same local IP and only the port identifies each connection. Never use only the IP, the GameServer listening port or the LoginServer address. Some sources replace the address the game client reports with the one the LoginServer saw; use the socket of the connection, not that value.

`authenticated` returns at once, never throws and ignores a null address. Keep the expressions you pass to it free of exceptions too, as in the examples above.

### 3. Receive the HWID (optional)

Skip this step when the GameServer only needs the history. When its own rules read a HWID field of the game client, call `authenticated` with a third argument, a listener for that one connection, instead of the call in step 2. The same call reports the login, so do not call both.

The HWID arrives from the adapter thread, usually within a second of the login and sometimes later. Keep it in a `volatile` field of the game client, so game threads always read the latest value, and let it start as `null`:

```java
private volatile String _hwid = null;

public String getHWID()
{
    return _hwid;
}

public void setHWID(String hwid)
{
    _hwid = hwid;
}
```

If the source already has this field from another anti-cheat, make it `volatile`, make sure it starts as `null`, and keep the existing getter and setter names, so every rule that reads it keeps working.

aCis, in `LoginServerThread`, right after `client.setState(GameClientState.AUTHED);`:

```java
final GameClient authed = client;
com.atlinguard.integration.AtlinGuardHwid.authenticated(
    authed.getAccountName(),
    new java.net.InetSocketAddress(authed.getConnection().getInetAddress(), authed.getConnection().getPort()),
    new com.atlinguard.integration.AtlinGuardHwid.Listener()
    {
        @Override
        public boolean alive()
        {
            return !authed.isDetached() && !authed.getConnection().isClosed();
        }

        @Override
        public void hwid(String hwid)
        {
            authed.setHWID(hwid);
        }
    });
```

Mobius, in `LoginServerThread`, right after `wcToRemove.gameClient.setSessionId(wcToRemove.sessionKey);`:

```java
final GameClient authed = wcToRemove.gameClient;
com.atlinguard.integration.AtlinGuardHwid.authenticated(
    wcToRemove.account,
    authed.getConnection().getRemoteSocketAddress(),
    new com.atlinguard.integration.AtlinGuardHwid.Listener()
    {
        @Override
        public boolean alive()
        {
            return !authed.isDetached() && authed.getConnection().isOpen();
        }

        @Override
        public void hwid(String hwid)
        {
            authed.setHWID(hwid);
        }
    });
```

The listener belongs to that one connection. `hwid` must write to that same client object, never look the client up again by account: if the player reconnects, a late answer for the old connection must not reach the new one. `alive()` lets the adapter stop early; return false once the client is detached or its connection is known to be closed. Some sources only mark a connection closed when the GameServer closes it, so `alive()` may stay true after the player drops; that is safe, because the AtlinGateway stops answering for a closed connection and the answer would only reach the old client object. `hwid` is called at most once, from the adapter thread; keep it to the assignment above, and keep both methods free of exceptions.

## Rules that read the HWID

`getHWID()` is `null` until the HWID arrives, and stays `null` if AtlinGuard cannot answer. Every rule must handle that:

- **Never use a placeholder.** A fixed value would make every player without a HWID look like the same machine and lock them all out of a limit; a random value per connection would let anyone bypass the limit while AtlinGuard is unreachable.
- **Refuse what needs a HWID, keep everything else.** Login, character selection and normal play never depend on the HWID. Actions that do (starting offline farm, entering an event with a per-machine limit, etc) should refuse with a short message such as "Please try again in a few seconds." when `getHWID()` is `null`.
- **Persist the HWID when the action starts.** Offline farm and anything else that outlives the connection must store the HWID at activation, inside the same synchronized block or transaction that checks the limit, so two accounts of the same machine cannot take the last slot at the same time. After the client disconnects, read the stored value; the live client field is gone.
- **Values saved by another anti-cheat do not match.** HWIDs stored by a previous anti-cheat use another format and will never be equal to AtlinGuard HWIDs. End or clear those records when switching, instead of comparing them with new values.

## Switching from another anti-cheat

- Remove the other anti-cheat from the game client and from the GameServer. Two anti-cheats in the same client conflict.
- Remove the code that read the HWID from the other anti-cheat, usually extra bytes read in the `AuthLogin` packet or a custom packet sent after it, and the `setHWID` call there. The AtlinGuard client sends the standard packet, so leftover reads can fail the login or set an empty HWID for everyone.
- Keep `setHWID` fed only by the listener above.
- Bans and links stored by HWID in the other anti-cheat cannot be converted: an account may log in from another machine tomorrow, so moving a ban through the account could punish the wrong machine. Ban again in the AtlinGuard panel when the machine shows up.

## Configuration

There is nothing to configure in the GameServer. `start()` reads the account adapter file that the server operator creates on the machine, with the AtlinGateway internal port and the adapter token:

- Windows: `%ProgramData%\AtlinGuard\adapter\account-adapter.json`, written by **Account integration** in AtlinGuard Setup.
- Linux: `/etc/atlinguard-adapter/account-adapter.json`, written by the operator as the operator manual describes.

Without the file the adapter stays off and logs `AtlinGuard: HWID history disabled (no account adapter file at ...)`. The GameServer and the AtlinGateway must run on the same machine, because the adapter only talks to `127.0.0.1`, and the account that runs the GameServer must be able to read the file. After the operator saves the integration again, restart the GameServer so the adapter reads the new file.

Every GameServer of the machine served by the same AtlinGuard installation, including the GameServers of additional worlds, calls `start()` and reads the same file: the AtlinGateway finds the world of each login by its connection. The account that runs each of those GameServers must be able to read the file. Only a GameServer served by a separate named installation, an advanced setup described in the operator manual, calls `com.atlinguard.integration.AtlinGuardHwid.start("<path of that installation's file>")` instead.

## Validation

1. At startup the GameServer log shows `AtlinGuard: HWID history enabled.`; no `AtlinGuard` line at all means `start()` is not being called.
2. Log in with an AtlinGuard client. The login appears in the AtlinGuard panel. With step 3, `getHWID()` returns a value within a few seconds, and it is the HWID the panel shows for that player.
3. With step 3, open two game windows on the same computer with two accounts: both get the same HWID. A second computer gets a different one.
4. Stop the AtlinGateway and log in again: the login works and, with step 3, `getHWID()` stays `null` and the actions that need a HWID refuse to start.

A refused login report shows `AtlinGuard: login report not accepted` once, with the reason. A failed HWID lookup shows one line such as `AtlinGuard: HWID lookup failed (AtlinGateway unreachable); retrying, login is unaffected.` and one line when lookups work again. `HTTP 401` means a wrong token, `HTTP 404` means the account integration is off in the panel, and `HTTP 409` means the adapter is sending an address that is not the player connection. An exception thrown by `alive()` or `hwid()` shows `AtlinGuard: HWID listener failed` once, with the exception name.
