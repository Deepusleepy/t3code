package dev.deepu.fast.app.settings

import dev.deepu.fast.core.facts.RouteKind as HintKind
import dev.deepu.fast.core.runtime.EnvironmentModel
import dev.deepu.fast.core.runtime.HostModel
import dev.deepu.fast.core.runtime.LinkStatus
import dev.deepu.fast.core.runtime.RouteEdit
import dev.deepu.fast.core.runtime.RouteKind
import dev.deepu.fast.core.runtime.RouteState
import dev.deepu.fast.core.runtime.SessionModel
import dev.deepu.fast.core.runtime.SignOutReason

enum class HostTone { Good, Busy, Warn, Bad }

class HostStatus(val text: String, val tone: HostTone)

object HostWords {
  fun visibility(enabled: Boolean) = if (enabled) "Enabled" else "Hidden on Home"
  const val HOME = "Show on Home"
  const val HIDDEN = "Hides threads, search results and new thread choices on this phone. The computer stays paired."

  fun status(environment: EnvironmentModel, host: HostModel?): HostStatus {
    val session = environment.session
    if (session is SessionModel.SignedOut) return HostStatus("Signed out", HostTone.Bad)
    return when (environment.link) {
      LinkStatus.Online -> {
        val kind = host?.routes?.firstOrNull { it.origin == host.activeOrigin }?.kind
        HostStatus(if (kind == null) "Connected" else "Connected over ${kind(kind).lowercase()}", HostTone.Good)
      }
      LinkStatus.Connecting -> HostStatus("Connecting…", HostTone.Busy)
      LinkStatus.Offline -> HostStatus("Not reachable right now. It reconnects on its own.", HostTone.Warn)
      LinkStatus.NeedsPairing -> HostStatus("Signed out. Pair again to reconnect.", HostTone.Bad)
      LinkStatus.Failed -> HostStatus("Could not be opened on this phone", HostTone.Bad)
    }
  }

  fun summary(environment: EnvironmentModel, host: HostModel?): String {
    val session = environment.session
    if (session is SessionModel.SignedOut) return signedOut(session.why)
    val status = status(environment, host).text
    val route = host?.activeOrigin
    return if (route == null) status else "$status · $route"
  }

  fun session(session: SessionModel): String =
    when (session) {
      SessionModel.Renewing -> "Signed in. The session renews while you use it. After 30 days without use the computer signs this phone out."
      is SessionModel.SignedOut -> signedOut(session.why)
    }

  fun signedOut(why: SignOutReason): String =
    when (why) {
      SignOutReason.LegacyBearer -> "Paired by an older version of this app. Pair again once to get a session that lasts."
      SignOutReason.Expired -> "Signed out after 30 days without use. Pair again to reconnect."
      SignOutReason.Revoked -> "Access for this phone was removed on the computer. Pair again to reconnect."
      SignOutReason.KeyLost -> "This phone's sign-in key is gone, for example after a restore. Pair again to reconnect."
      SignOutReason.Refused -> "The computer no longer accepts this phone's session. Pair again to reconnect."
      SignOutReason.ClockSkew -> "This phone's clock is too far from the computer's. Set the right time, then pair again."
    }

  fun kind(kind: RouteKind): String =
    when (kind) {
      RouteKind.Lan -> "Local network"
      RouteKind.Tailnet -> "Tailscale"
      RouteKind.Tunnel -> "Tunnel"
      RouteKind.Other -> "Internet"
    }

  fun kind(kind: HintKind): String =
    when (kind) {
      HintKind.Lan -> "Local network"
      HintKind.Tailnet -> "Tailscale"
    }

  fun state(state: RouteState): String =
    when (state) {
      RouteState.Active -> "In use"
      RouteState.Standby -> "Standby"
      RouteState.Unreachable -> "Not reachable"
      RouteState.WrongHost -> "Answers as a different computer"
      RouteState.Blocked -> "Blocked: plain http for a computer paired over https"
    }

  fun edit(edit: RouteEdit): String? =
    when (edit) {
      RouteEdit.Idle -> null
      RouteEdit.Checking -> "Checking that address…"
      RouteEdit.Added -> "Address added."
      RouteEdit.Removed -> "Address removed."
      RouteEdit.InvalidAddress -> "That is not an address. Use a form like http://192.168.1.20:3773."
      RouteEdit.Duplicate -> "This computer already has that address."
      RouteEdit.WrongHost -> "That address answers as a different computer. Nothing was sent to it."
      RouteEdit.Unreachable -> "Could not reach this computer at that address."
      RouteEdit.WouldDowngrade -> "This computer was paired over https. Plain http is allowed only on Tailscale."
      RouteEdit.LastRoute -> "A computer needs at least one address. Forget the computer to remove it."
      RouteEdit.Missing -> "That address was already removed."
      RouteEdit.StorageFailed -> "Could not save that change on this phone."
    }

  fun editFailed(edit: RouteEdit): Boolean = edit != RouteEdit.Idle && edit != RouteEdit.Checking && edit != RouteEdit.Added && edit != RouteEdit.Removed
}
