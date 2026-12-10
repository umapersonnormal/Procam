package com.ultracamera.pro.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.ultracamera.imaging.Version
import com.ultracamera.pro.BuildConfig
import com.ultracamera.pro.R
import com.ultracamera.pro.UltraCameraApp
import com.ultracamera.pro.storage.MediaSaver

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(R.string.settings)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(android.R.id.content, SettingsFragment()).commit()
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    class SettingsFragment : PreferenceFragmentCompat() {
        private val settings get() = (requireActivity().application as UltraCameraApp).settings

        private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                requireContext().contentResolver.takePersistableUriPermission(uri, flags)
                settings.storageTreeUri = uri.toString()
            } catch (e: SecurityException) {
                settings.storageTreeUri = null
            }
            updateStorageSummary()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            findPreference<Preference>("storage_pick")?.setOnPreferenceClickListener { chooseStorage(); true }
            findPreference<Preference>("hardware_report")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), HardwareReportActivity::class.java)); true
            }
            findPreference<Preference>("licenses")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), TextAssetActivity::class.java)
                    .putExtra(TextAssetActivity.EXTRA_ASSET, "THIRD_PARTY_LICENSES.txt")
                    .putExtra(TextAssetActivity.EXTRA_TITLE, getString(R.string.licenses)))
                true
            }
            findPreference<Preference>("version")?.summary = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${Version.NAME}"
            updateStorageSummary()
        }

        private fun chooseStorage() {
            val opts = arrayOf("Padrão: Fotos/DCIM/${MediaSaver.ROOT_FOLDER}", "Escolher outra pasta (cartão SD, pasta do usuário)…")
            AlertDialog.Builder(requireContext()).setTitle("Local de armazenamento").setItems(opts) { _, i ->
                if (i == 0) {
                    settings.storageTreeUri?.let { old ->
                        try {
                            requireContext().contentResolver.releasePersistableUriPermission(Uri.parse(old),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        } catch (_: Exception) {}
                    }
                    settings.storageTreeUri = null
                    updateStorageSummary()
                } else pickTree.launch(null)
            }.show()
        }

        private fun updateStorageSummary() {
            val p = findPreference<Preference>("storage_pick") ?: return
            val tree = settings.storageTreeUri
            p.summary = if (tree == null) "DCIM/${MediaSaver.ROOT_FOLDER} (galeria do sistema)" else {
                val name = try { DocumentFile.fromTreeUri(requireContext(), Uri.parse(tree))?.name } catch (e: Exception) { null }
                "Pasta escolhida: ${name ?: tree}"
            }
        }
    }
}
