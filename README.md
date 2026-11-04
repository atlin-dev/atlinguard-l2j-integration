<p>
  <img src="AtlinGuard-logo-inline.svg" alt="AtlinGuard" width="300">
</p>

# Account/HWID history for L2J GameServers

This guide is for whoever maintains the L2J GameServer source. The integration tells [AtlinGuard](https://atlinguard.com) which account logged in, on which connection, after the LoginServer accepts the account. AtlinGuard already knows which machine is behind each connection, so it can record the account with its machine. It is optional and observation-only: it never decides a login, and the GameServer keeps working normally when it is disabled, unconfigured, or when AtlinGuard is unreachable.

The integration does not touch any packet. The game client sends nothing new to the GameServer.

## Installation

Copy `AtlinGuardHwid.java` (Java 8 or later, no dependencies) into the GameServer source under the `com.atlinguard.integration` package. To use another package, change its `package` line.

## Integration

There are two insertions in the source. The examples below come from tested integrations in aCis (Interlude) and L2JMobius (High Five, Classic and Essence). In other forks the class and method names change, but the insertion points are equivalent.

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

The address must be the remote IP and port of the connection the GameServer accepted. Players reach the GameServer through the AtlinGuard gateway, so they all show the same local IP and only the port identifies each connection. Never use only the IP, the GameServer listening port or the LoginServer address.

`authenticated` never throws and ignores a null address. Keep the expressions you pass to it free of exceptions too, as in the examples above.

## Configuration

Copy `AtlinGuard.ini` to the GameServer `config` folder and fill in the values from the server operator. The GameServer and the TenantServer must run on the same machine, because the adapter only talks to `127.0.0.1`.

| Key | Value |
|---|---|
| `AccountAdapterTokenFile` | path of the token file, readable by the account that runs the GameServer; empty keeps the adapter disabled |
| `TenantServerPort` | TenantServer internal port on `127.0.0.1`, default `28930` |

When configured, the GameServer log shows `AtlinGuard: HWID history enabled.` at startup; no `AtlinGuard` line at all means `start()` is not being called. A refused report shows `AtlinGuard: login report not accepted` once, with the reason, and login must keep working with the TenantServer stopped.
