package com.androidchat.app.ui.profile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.androidchat.app.databinding.ActivityProfileBinding
import com.androidchat.app.data.remote.FirebaseRepository
import com.androidchat.app.utils.toast
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.ByteArrayOutputStream

class ProfileActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProfileBinding
    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()
    private val firebase = FirebaseRepository()

    private val avatarPickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let { uploadAvatar(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply { title = "Profile"; setDisplayHomeAsUpEnabled(true) }

        val user = auth.currentUser ?: return
        binding.etName.setText(user.displayName)
        binding.tvEmail.setText(user.email)

        // Load username + avatar from Firestore
        lifecycleScope.launch {
            try {
                val doc = db.collection("users").document(user.uid).get().await()
                binding.etUsername.setText(doc.getString("username") ?: "")
                val avatarBase64 = doc.getString("avatarBase64")
                if (!avatarBase64.isNullOrEmpty()) {
                    showAvatarFromBase64(avatarBase64)
                }
            } catch (_: Exception) {}
        }

        // Tap avatar to change it
        binding.ivAvatar.setOnClickListener {
            avatarPickerLauncher.launch("image/*")
        }

        binding.btnSave.setOnClickListener { saveProfile() }
        binding.btnDeleteAccount.setOnClickListener { confirmDeleteAccount() }
        setupAppLockToggle()
    }

    /**
     * Fingerprint lock toggle. Hidden entirely on devices with no fingerprint and no
     * screen lock, since offering a switch that can't work would just confuse people.
     */
    private fun setupAppLockToggle() {
        if (!com.androidchat.app.utils.AppLock.canAuthenticate(this)) {
            binding.switchAppLock.visibility = View.GONE
            binding.tvAppLockHint.text = "Set a screen lock on your phone to enable app lock."
            return
        }
        binding.switchAppLock.isChecked = com.androidchat.app.utils.AppLock.isEnabled(this)
        binding.switchAppLock.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                // Prove the lock works before turning it on, so nobody locks themselves out.
                com.androidchat.app.utils.AppLock.prompt(
                    activity = this,
                    onSuccess = {
                        com.androidchat.app.utils.AppLock.setEnabled(this, true)
                        toast("App lock enabled")
                    },
                    onFailed = { binding.switchAppLock.isChecked = false }
                )
            } else {
                com.androidchat.app.utils.AppLock.setEnabled(this, false)
                toast("App lock disabled")
            }
        }
    }

    private fun confirmDeleteAccount() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete Account")
            .setMessage(
                "This permanently deletes your account, profile, and photo. " +
                "This cannot be undone. Continue?"
            )
            .setPositiveButton("Delete") { _, _ -> deleteAccount() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteAccount() {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                firebase.deleteAccount()
                // Wipe local chat history for this device
                com.androidchat.app.data.local.AppDatabase.getInstance(applicationContext).clearAllTables()
                toast("Your account has been deleted")
                startActivity(
                    android.content.Intent(this@ProfileActivity,
                        com.androidchat.app.ui.auth.LoginActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                  android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                finishAffinity()
            } catch (e: com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException) {
                binding.progressBar.visibility = View.GONE
                // Firebase requires a fresh login before deleting an account for security.
                androidx.appcompat.app.AlertDialog.Builder(this@ProfileActivity)
                    .setTitle("Please Sign In Again")
                    .setMessage(
                        "For your security, please log out and sign back in, then delete " +
                        "your account. Log out now?"
                    )
                    .setPositiveButton("Log Out") { _, _ ->
                        auth.signOut()
                        startActivity(
                            android.content.Intent(this@ProfileActivity,
                                com.androidchat.app.ui.auth.LoginActivity::class.java)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                          android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        )
                        finishAffinity()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } catch (e: Exception) {
                binding.progressBar.visibility = View.GONE
                toast(e.message ?: "Failed to delete account")
            }
        }
    }

    private fun uploadAvatar(uri: Uri) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val stream = contentResolver.openInputStream(uri) ?: return@launch
                val original = BitmapFactory.decodeStream(stream)
                stream.close()

                // Scale to 200×200 for avatar
                val size = 200
                val scaled = Bitmap.createScaledBitmap(original, size, size, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)

                val uid = auth.currentUser?.uid ?: return@launch
                firebase.updateAvatar(uid, base64)
                showAvatarFromBase64(base64)
                toast("Profile photo updated")
            } catch (e: Exception) {
                toast("Failed to update photo: ${e.message}")
            } finally {
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun showAvatarFromBase64(base64: String) {
        try {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            binding.ivAvatar.setImageBitmap(bitmap)
        } catch (_: Exception) {}
    }

    private fun saveProfile() {
        val name = binding.etName.text.toString().trim()
        if (name.isEmpty()) { toast("Name cannot be empty"); return }

        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                auth.currentUser?.apply {
                    updateProfile(UserProfileChangeRequest.Builder().setDisplayName(name).build()).await()
                    db.collection("users").document(uid).update("displayName", name).await()
                }
                toast("Profile updated")
            } catch (e: Exception) {
                toast(e.message ?: "Update failed")
            } finally {
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
