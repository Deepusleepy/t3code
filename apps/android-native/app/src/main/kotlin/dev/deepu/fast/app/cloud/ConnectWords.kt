package dev.deepu.fast.app.cloud

import dev.deepu.fast.core.cloud.CloudFailure
import dev.deepu.fast.core.cloud.HostMismatch
import dev.deepu.fast.core.cloud.RelayUnavailable
import dev.deepu.fast.core.net.TransportUnreachable

internal enum class Factor(val strategy: String, val label: String, val action: String) {
  Email("email_code", "Email code", "Send email code"),
  Password("password", "Password", "Use password"),
  Totp("totp", "Authenticator code", "Use authenticator"),
  Backup("backup_code", "Backup code", "Use backup code"),
}

internal object ConnectWords {
  const val title = "T3 Connect"
  const val unsupported = "This account requires a sign-in method that isn’t available here."
  const val expired = "Code expired"
  const val retry = "Try again"

  fun remaining(seconds: Long) = if (seconds <= 0) expired
    else "Expires in ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

  fun failure(error: Exception) = when (error) {
    is TransportUnreachable -> "Can’t reach the service. Check your connection and try again."
    is RelayUnavailable -> "T3 Connect is temporarily unavailable. Try again later."
    is HostMismatch -> "This host’s identity or protocol changed. Check the host before reconnecting."
    is CloudFailure -> when {
      error.status == 429 -> "Too many attempts. Wait before trying again."
      error.code == "form_password_incorrect" -> "Incorrect password. Try again."
      error.code == "form_identifier_not_found" -> "No account found for this email."
      error.code == "verification_expired" -> "This code expired. Request a new one."
      error.code == "form_code_incorrect" -> "Incorrect code. Try again."
      error.status == 422 -> "Check the details you entered and try again."
      error.status == 401 || error.status == 403 -> "Access denied. Check your account and try again."
      else -> "T3 Connect couldn’t complete the request. Try again."
    }
    else -> "Couldn’t finish this step. Try again."
  }
}
