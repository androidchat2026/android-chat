package com.androidchat.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.androidchat.app.ui.auth.LoginActivity
import com.androidchat.app.ui.conversations.ConversationsActivity
import com.androidchat.app.utils.AppLock
import com.google.firebase.auth.FirebaseAuth

@SuppressLint("CustomSplashScreen")
class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val user = FirebaseAuth.getInstance().currentUser
        val next = when {
            user == null -> LoginActivity::class.java
            !user.isEmailVerified -> {
                // Signed in but never verified — sign out and ask them to verify
                FirebaseAuth.getInstance().signOut()
                LoginActivity::class.java
            }
            else -> ConversationsActivity::class.java
        }

        // App lock only guards the chats — never the login screen, or a user who
        // enabled the lock and then changed device could be locked out of signing in.
        if (next == ConversationsActivity::class.java &&
            AppLock.isEnabled(this) &&
            !AppLock.unlockedThisSession &&
            AppLock.canAuthenticate(this)
        ) {
            AppLock.prompt(
                activity = this,
                onSuccess = { goTo(next) },
                onFailed = { finish() } // backed out — leave the app closed, not open
            )
            return
        }

        goTo(next)
    }

    private fun goTo(target: Class<*>) {
        startActivity(Intent(this, target))
        finish()
    }
}
