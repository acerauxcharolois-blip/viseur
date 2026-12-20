package com.aceraux.viseur

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var info: TextView
    private var bitmap: Bitmap? = null

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                contentResolver.openInputStream(uri)?.use {
                    bitmap = BitmapFactory.decodeStream(it)
                }
                imageView.setImageBitmap(bitmap)
                info.text = "Touche l'endroit cible sur l'image"
            }
        }

    private val askNotif =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val projection =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val d = r.data
            if (r.resultCode == Activity.RESULT_OK && d != null) {
                val i = Intent(this, OverlayService::class.java)
                i.putExtra("code", r.resultCode)
                i.putExtra("data", d)
                startForegroundService(i)
                moveTaskToBack(true)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(24, 48, 24, 24)

        val b1 = Button(this)
        b1.text = "1. Importer la capture du jeu"
        b1.setOnClickListener { pickImage.launch("image/*") }

        info = TextView(this)
        info.text = "Importe une capture d'écran du jeu"
        info.setPadding(0, 16, 0, 16)

        imageView = ImageView(this)
        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
        imageView.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) markTarget(e.x, e.y)
            true
        }

        val b2 = Button(this)
        b2.text = "2. Lancer le bouton flottant"
        b2.setOnClickListener { launchOverlay() }

        root.addView(b1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(info, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(imageView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(b2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun markTarget(x: Float, y: Float) {
        val bmp = bitmap ?: return
        val inv = Matrix()
        imageView.imageMatrix.invert(inv)
        val pt = floatArrayOf(x, y)
        inv.mapPoints(pt)
        val half = 48
        if (bmp.width < half * 2 || bmp.height < half * 2) return
        val cx = pt[0].toInt().coerceIn(half, bmp.width - half)
        val cy = pt[1].toInt().coerceIn(half, bmp.height - half)
        val tpl = Bitmap.createBitmap(bmp, cx - half, cy - half, half * 2, half * 2)
        FileOutputStream(File(filesDir, "cible.png")).use {
            tpl.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        info.text = "Cible enregistrée. Tu peux lancer le bouton flottant."
    }

    private fun launchOverlay() {
        if (!File(filesDir, "cible.png").exists()) {
            info.text = "Marque d'abord la cible sur l'image"
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            info.text = "Autorise l'affichage par-dessus les autres applis, puis reviens"
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection.launch(mpm.createScreenCaptureIntent())
    }
}
