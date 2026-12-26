package cn.shipan.app

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Base64
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.activity.viewModels
import androidx.compose.runtime.SideEffect
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val host: AndroidHost by viewModels()
    private val camera = registerForActivityResult(TakePicture()) { ok ->
        val file = host.cameraFile
        val uri = host.cameraUri
        host.cameraFile = null
        host.cameraUri = null
        if (ok && file != null && uri != null) host.photo {
            try { readPhoto(contentResolver, uri) } finally { file.delete() }
        } else file?.delete()
    }
    private val gallery = registerForActivityResult(GetContent()) { uri ->
        if (uri != null) host.photo { readPhoto(contentResolver, uri) }
    }
    private val speech = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val heard = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!heard.isNullOrBlank()) host.onSpeech?.invoke(heard) else host.notice("没有听清，请重试。")
        }
        host.onSpeech = null
    }
    private val input = registerForActivityResult(OpenDocument()) { uri -> host.readBackup(uri) }
    private val output = registerForActivityResult(CreateDocument("application/json")) { uri -> host.writeBackup(uri) }

    fun choose(which:Int, name:String="") {
        try {
            when(which) {
                0 -> {
                    val dir = File(cacheDir, "photos").apply { mkdirs() }
                    val file = File(dir, "capture.jpg")
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    host.cameraFile = file
                    host.cameraUri = uri
                    camera.launch(uri)
                }
                1 -> gallery.launch("image/*")
                2 -> speech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                })
                3 -> input.launch(arrayOf("application/json","text/plain","application/octet-stream"))
                4 -> output.launch(name)
            }
        } catch (_: Exception) {
            host.cameraFile?.delete()
            host.cameraFile = null
            host.cameraUri = null
            host.notice("设备未提供此功能，可改用文字或手填。")
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        host.activity=this
        setContent {
            val vm=host.model
            SideEffect {
                WindowCompat.getInsetsController(window,window.decorView).apply {
                    isAppearanceLightStatusBars=false
                    isAppearanceLightNavigationBars=vm.light
                }
            }
            Shipan(vm)
        }
    }
    override fun onDestroy() {
        if (host.activity === this) host.activity=null
        super.onDestroy()
    }
}

class AndroidHost(private val app:Application): AndroidViewModel(app), Platform {
    var activity: MainActivity? = null
    private val db = Room.databaseBuilder(app,Ledger::class.java,"shipan.db").build()
    private val prefs=app.getSharedPreferences("settings",0)
    private val vault=AndroidVault(app)
    override val version = BuildConfig.VERSION_NAME
    val model by lazy { MarketModel(this,viewModelScope) }
    override fun preference(key:String) = prefs.all[key]?.toString()
    override fun setPreference(key:String,value:String) {
        val editor=prefs.edit()
        when(key) {
            "defaultIndex","defaultPeriod","maMask","sex","activity" -> editor.putInt(key,value.toInt())
            "demo","paperTheme3","macd","profileReady","annualSim","averageView" -> editor.putBoolean(key,value.toBoolean())
            else -> editor.putString(key,value)
        }
        editor.apply()
    }
    override fun readRows(book:Int) = JSONObject(db.records().read(book).associate {it.stamp to it.body}).toString()
    override fun writeRows(book:Int,rows:String,replace:Boolean):Boolean {
        val data=JSONObject(rows)
        val entries=data.keys().asSequence().map { Ledger.Record(book,it,data.getString(it)) }.toList()
        db.runInTransaction {
            if(replace) db.records().clear(book)
            db.records().put(entries)
        }
        return true
    }
    override fun notice(message:String) { Toast.makeText(app,message,Toast.LENGTH_SHORT).show() }
    private var onBackup: ((String)->Unit)? = null
    private var pending: String? = null
    var onSpeech: ((String)->Unit)? = null
    private var onPhoto: ((String)->Unit)? = null
    var cameraFile: File? = null
    var cameraUri: Uri? = null

    override fun pickBackup(done:(String)->Unit) { onBackup=done; activity?.choose(3) }
    override fun exportBackup(name:String,data:String) { pending=data; activity?.choose(4,name) }
    override fun pickPhoto(camera:Boolean,done:(String)->Unit) { onPhoto=done; activity?.choose(if(camera) 0 else 1) }
    override fun dictate(done:(String)->Unit) { onSpeech=done; activity?.choose(2) }

    fun readBackup(uri:Uri?) {
        val done=onBackup ?: return
        onBackup=null
        if (uri==null) return
        viewModelScope.launch {
            try {
                done(withContext(Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readBounded(16*1024*1024).decodeToString() }
                })
            } catch (_:Exception) { notice("无法读取备份，请检查文件大小和权限。") }
        }
    }
    fun writeBackup(uri:Uri?) {
        val data=pending ?: return
        pending=null
        if(uri==null) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openOutputStream(uri,"wt")).use { it.write(data.encodeToByteArray()) }
                }
                notice("已导出当前账本")
            } catch (_:Exception) { notice("导出失败，请更换位置。") }
        }
    }
    fun photo(read:()->Bitmap) {
        val done=onPhoto ?: return
        onPhoto=null
        viewModelScope.launch {
            try {
                done(withContext(Dispatchers.IO) {
                    val bytes=ByteArrayOutputStream()
                    check(read().compress(Bitmap.CompressFormat.JPEG,85,bytes))
                    Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
                })
            } catch (_:Exception) { notice("图片读取失败，请选择 24 MB 内的图片或手填。") }
        }
    }
    override fun hasKey() = vault.configured()
    override fun storeKey(token:String): Boolean { vault.save(token); return true }
    override fun host(url:String) = runCatching {
        URI(url).takeIf { it.scheme.equals("https",true) && it.userInfo==null }?.host?.takeIf {it.isNotBlank()}
    }.getOrNull()
    override fun post(url:String,body:String,jpeg:Boolean,authenticated:Boolean,done:(Int,String)->Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result=runCatching {
                require(host(url)!=null)
                val connection=URI(url).toURL().openConnection() as HttpsURLConnection
                try {
                    connection.instanceFollowRedirects=false
                    connection.useCaches=false
                    connection.requestMethod="POST"
                    connection.connectTimeout=12000
                    connection.readTimeout=50000
                    connection.doOutput=true
                    connection.setRequestProperty("Content-Type",if(jpeg) "image/jpeg" else "application/json; charset=utf-8")
                    if(authenticated) {
                        require(url=="https://api.deepseek.com/chat/completions")
                        connection.setRequestProperty("Authorization","Bearer "+vault.token())
                    }
                    val data=if(jpeg) Base64.decode(body,Base64.NO_WRAP) else body.encodeToByteArray()
                    connection.setFixedLengthStreamingMode(data.size)
                    connection.outputStream.use {it.write(data)}
                    val status=connection.responseCode
                    status to if(status in 200..299) connection.inputStream.use {it.readBounded(512*1024).decodeToString()} else ""
                } finally { connection.disconnect() }
            }.getOrDefault(0 to "")
            done(result.first,result.second)
        }
    }
    override fun onCleared() { db.close() }
}
