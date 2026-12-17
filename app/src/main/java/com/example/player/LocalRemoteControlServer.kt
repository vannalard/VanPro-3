package com.example.player

import android.util.Base64
import com.example.model.VideoItem
import com.example.model.YouTubeUtils
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class RemotePlaybackState(
    val title: String?,
    val isPlaying: Boolean,
    val queue: List<VideoItem> = emptyList(),
    val currentIndex: Int = -1
)

data class RemoteSearchResponse(
    val items: List<VideoItem> = emptyList(),
    val error: String? = null,
    val nextPageToken: String? = null
)

class LocalRemoteControlServer private constructor(
    private val address: String,
    private val onTogglePlayback: () -> Unit,
    private val onNext: () -> Unit,
    private val onPlayVideo: (String, String) -> Unit,
    private val onEnqueueVideo: (String, String) -> Unit,
    private val onPlayQueueItem: (Int) -> Unit,
    private val searchVideos: (String, String?) -> RemoteSearchResponse,
    private val searchSuggestions: (String) -> List<String>,
    private val playbackState: () -> RemotePlaybackState
) : Closeable {
    private val token = ByteArray(24).also(SecureRandom()::nextBytes).let {
        Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress("0.0.0.0", 0))
    }
    private val workers = Executors.newFixedThreadPool(4)
    private val running = AtomicBoolean(true)

    val url: String = "http://$address:${serverSocket.localPort}/?token=$token"

    init {
        Thread(::acceptConnections, "VanPro-Remote-Server").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket.close() }
        workers.shutdownNow()
    }

    private fun acceptConnections() {
        while (running.get()) {
            try {
                val socket = serverSocket.accept()
                workers.execute { handleConnection(socket) }
            } catch (error: IOException) {
                if (running.get()) close()
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 5_000
                val input = client.getInputStream()
                val requestLine = readAsciiLine(input) ?: return
                val requestParts = requestLine.split(' ', limit = 3)
                if (requestParts.size != 3) {
                    respond(client, 400, "Bad Request", "Invalid request")
                    return
                }

                val headers = mutableMapOf<String, String>()
                var headerBytes = 0
                while (true) {
                    val line = readAsciiLine(input) ?: return
                    headerBytes += line.length
                    if (headerBytes > MAX_HEADER_BYTES) {
                        respond(client, 431, "Request Header Fields Too Large", "Headers too large")
                        return
                    }
                    if (line.isEmpty()) break
                    val separator = line.indexOf(':')
                    if (separator > 0) {
                        headers[line.substring(0, separator).trim().lowercase()] =
                            line.substring(separator + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength !in 0..MAX_BODY_BYTES) {
                    respond(client, 413, "Payload Too Large", "Request body too large")
                    return
                }
                val body = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val count = input.read(body, read, contentLength - read)
                    if (count < 0) return
                    read += count
                }

                val uri = runCatching { URI(requestParts[1]) }.getOrNull()
                if (uri == null) {
                    respond(client, 400, "Bad Request", "Invalid URL")
                    return
                }

                val query = parseQuery(uri.rawQuery.orEmpty())
                val suppliedToken = if (uri.path == "/") {
                    query["token"]
                } else {
                    headers["authorization"]?.removePrefix("Bearer ")
                }
                if (!constantTimeTokenMatch(suppliedToken)) {
                    respond(client, 403, "Forbidden", "Pair with VanPro again")
                    return
                }

                when {
                    requestParts[0] == "GET" && uri.path == "/" ->
                        respond(client, 200, "OK", REMOTE_PAGE, "text/html; charset=utf-8")

                    requestParts[0] == "GET" && uri.path == "/api/state" -> {
                        val state = playbackState()
                        val queue = state.queue.map { item ->
                            JSONObject()
                                .put("videoId", item.videoId)
                                .put("title", item.title)
                                .put("thumbnail", YouTubeUtils.getThumbUrl(item.videoId))
                        }
                        val json = JSONObject()
                            .put("title", state.title ?: JSONObject.NULL)
                            .put("isPlaying", state.isPlaying)
                            .put("queue", org.json.JSONArray(queue))
                            .put("currentIndex", state.currentIndex)
                            .toString()
                        respond(client, 200, "OK", json, "application/json; charset=utf-8")
                    }

                    requestParts[0] == "POST" && uri.path == "/api/search" -> {
                        val payload = runCatching {
                            JSONObject(String(body, StandardCharsets.UTF_8))
                        }.getOrNull()
                        val query = payload?.optString("query")?.trim()
                        val pageToken = payload?.optString("pageToken")
                            ?.takeIf { it.isNotBlank() && it != "null" }
                        if (query.isNullOrBlank() || query.length > MAX_SEARCH_QUERY_LENGTH) {
                            respond(client, 400, "Bad Request", """{"error":"Enter a search term (up to 200 characters)."}""", "application/json; charset=utf-8")
                            return
                        }
                        if (pageToken != null && pageToken.length > MAX_PAGE_TOKEN_LENGTH) {
                            respond(client, 400, "Bad Request", """{"error":"Invalid page token"}""", "application/json; charset=utf-8")
                            return
                        }
                        val result = searchVideos(query, pageToken)
                        val results = result.items.take(MAX_SEARCH_RESULTS).map { item ->
                            JSONObject()
                                .put("videoId", item.videoId)
                                .put("title", item.title)
                                .put("thumbnail", YouTubeUtils.getThumbUrl(item.videoId))
                        }
                        val json = JSONObject()
                            .put("items", org.json.JSONArray(results))
                            .put("error", result.error ?: JSONObject.NULL)
                            .put("nextPageToken", result.nextPageToken ?: JSONObject.NULL)
                            .toString()
                        respond(client, 200, "OK", json, "application/json; charset=utf-8")
                    }

                    requestParts[0] == "POST" && uri.path == "/api/suggestions" -> {
                        val query = runCatching {
                            JSONObject(String(body, StandardCharsets.UTF_8)).optString("query").trim()
                        }.getOrNull()
                        if (query.isNullOrBlank() || query.length > MAX_SEARCH_QUERY_LENGTH) {
                            respond(client, 400, "Bad Request", """{"error":"Invalid search term"}""", "application/json; charset=utf-8")
                            return
                        }
                        val suggestions = searchSuggestions(query).take(MAX_SEARCH_SUGGESTIONS)
                        val json = JSONObject()
                            .put("items", org.json.JSONArray(suggestions))
                            .toString()
                        respond(client, 200, "OK", json, "application/json; charset=utf-8")
                    }

                    requestParts[0] == "POST" && uri.path == "/api/control" -> {
                        val payload = runCatching {
                            JSONObject(String(body, StandardCharsets.UTF_8))
                        }.getOrNull()
                        val command = payload?.optString("command").orEmpty()
                        val videoId = payload?.optString("videoId").orEmpty()
                        val title = payload?.optString("title").orEmpty().take(MAX_TITLE_LENGTH)
                        when (command) {
                            "toggle" -> onTogglePlayback()
                            "next" -> onNext()
                            "play" -> {
                                if (YouTubeUtils.extractVideoId(videoId).isEmpty()) {
                                    respond(client, 400, "Bad Request", "Invalid video ID")
                                    return
                                }
                                onPlayVideo(videoId, title.ifBlank { "YouTube ($videoId)" })
                            }
                            "enqueue" -> {
                                if (YouTubeUtils.extractVideoId(videoId).isEmpty()) {
                                    respond(client, 400, "Bad Request", "Invalid video ID")
                                    return
                                }
                                onEnqueueVideo(videoId, title.ifBlank { "YouTube ($videoId)" })
                            }
                            "playQueue" -> {
                                val index = payload?.optInt("index", -1) ?: -1
                                if (index < 0) {
                                    respond(client, 400, "Bad Request", "Invalid queue index")
                                    return
                                }
                                onPlayQueueItem(index)
                            }
                            else -> {
                                respond(client, 400, "Bad Request", "Unsupported command")
                                return
                            }
                        }
                        respond(client, 200, "OK", """{"ok":true}""", "application/json; charset=utf-8")
                    }

                    else -> respond(client, 404, "Not Found", "Not found")
                }
            } catch (_: IOException) {
                respond(client, 400, "Bad Request", "Request could not be read")
            } catch (_: RuntimeException) {
                respond(client, 500, "Internal Server Error", "Remote command failed")
            }
        }
    }

    private fun constantTimeTokenMatch(candidate: String?): Boolean {
        if (candidate == null) return false
        return MessageDigest.isEqual(
            token.toByteArray(StandardCharsets.UTF_8),
            candidate.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun parseQuery(query: String): Map<String, String> =
        query.split('&').mapNotNull { parameter ->
            val separator = parameter.indexOf('=')
            if (separator < 0) null
            else parameter.substring(0, separator) to parameter.substring(separator + 1)
        }.toMap()

    private fun respond(
        socket: Socket,
        status: Int,
        reason: String,
        content: String,
        contentType: String = "text/plain; charset=utf-8"
    ) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src https://i.ytimg.com; connect-src 'self'; base-uri 'none'; form-action 'none'\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        runCatching {
            socket.getOutputStream().apply {
                write(headers)
                write(bytes)
                flush()
            }
        }
    }

    private fun readAsciiLine(input: java.io.InputStream): String? {
        val line = ByteArrayOutputStream()
        while (line.size() <= MAX_HEADER_BYTES) {
            val byte = input.read()
            if (byte < 0) return if (line.size() == 0) null else line.toString("US-ASCII")
            if (byte == '\n'.code) {
                val bytes = line.toByteArray()
                val length = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, length, StandardCharsets.US_ASCII)
            }
            line.write(byte)
        }
        throw IOException("Request line is too long")
    }

    companion object {
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 2 * 1024
        private const val MAX_SEARCH_QUERY_LENGTH = 200
        private const val MAX_SEARCH_RESULTS = 50
        private const val MAX_SEARCH_SUGGESTIONS = 8
        private const val MAX_PAGE_TOKEN_LENGTH = 1_024
        private const val MAX_TITLE_LENGTH = 300

        fun start(
            onTogglePlayback: () -> Unit,
            onNext: () -> Unit,
            onPlayVideo: (String, String) -> Unit,
            onEnqueueVideo: (String, String) -> Unit,
            onPlayQueueItem: (Int) -> Unit,
            searchVideos: (String, String?) -> RemoteSearchResponse,
            searchSuggestions: (String) -> List<String>,
            playbackState: () -> RemotePlaybackState
        ): LocalRemoteControlServer {
            val address = findPrivateIpv4Address()
                ?: throw IOException("Connect this device to a Wi-Fi network and try again.")
            return LocalRemoteControlServer(
                address,
                onTogglePlayback,
                onNext,
                onPlayVideo,
                onEnqueueVideo,
                onPlayQueueItem,
                searchVideos,
                searchSuggestions,
                playbackState
            )
        }

        internal fun startForAddress(
            address: String,
            onTogglePlayback: () -> Unit,
            onNext: () -> Unit,
            onPlayVideo: (String, String) -> Unit,
            onEnqueueVideo: (String, String) -> Unit,
            onPlayQueueItem: (Int) -> Unit,
            searchVideos: (String, String?) -> RemoteSearchResponse,
            searchSuggestions: (String) -> List<String>,
            playbackState: () -> RemotePlaybackState
        ): LocalRemoteControlServer =
            LocalRemoteControlServer(
                address,
                onTogglePlayback,
                onNext,
                onPlayVideo,
                onEnqueueVideo,
                onPlayQueueItem,
                searchVideos,
                searchSuggestions,
                playbackState
            )

        private fun findPrivateIpv4Address(): String? {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            val candidates = mutableListOf<Pair<Int, InetAddress>>()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!runCatching { networkInterface.isUp && !networkInterface.isLoopback }.getOrDefault(false)) {
                    continue
                }
                val priority = when {
                    networkInterface.name.startsWith("wlan", ignoreCase = true) -> 0
                    networkInterface.name.startsWith("wifi", ignoreCase = true) -> 0
                    networkInterface.name.startsWith("ap", ignoreCase = true) -> 1
                    else -> 2
                }
                if (priority == 2) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val candidate = addresses.nextElement()
                    if (candidate is Inet4Address && isPrivateIpv4(candidate)) {
                        candidates += priority to candidate
                    }
                }
            }
            return candidates.minByOrNull { it.first }?.second?.hostAddress
        }

        private fun isPrivateIpv4(address: InetAddress): Boolean {
            val octets = address.address.map { it.toInt() and 0xff }
            return octets[0] == 10 ||
                (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168)
        }

        private val REMOTE_PAGE = """
            <!doctype html>
            <html lang="th">
            <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,viewport-fit=cover">
            <meta name="color-scheme" content="dark">
            <title>VanPro Remote</title>
            <style>
              *{box-sizing:border-box}body{margin:0;min-height:100vh;min-height:100dvh;
              background:#101014;color:#fff;font:16px system-ui,sans-serif;padding:0}
              main{width:100%;min-height:100vh;min-height:100dvh;padding:
              max(18px,env(safe-area-inset-top)) 16px max(18px,env(safe-area-inset-bottom));
              height:100vh;height:100dvh;min-height:0;display:flex;flex-direction:column;
              overflow:hidden;background:#1b1b22}
              h1{flex:none;margin:0 0 2px;font-size:22px;color:#75d5ff}p{flex:none;color:#c3c3cf;margin:0 0 6px}
              h2{flex:none;font-size:16px;margin:8px 0;color:#d9d9e3}
              #title{flex:none;width:100%;min-width:0;min-height:20px;height:20px;
              overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:14px;
              font-weight:600;line-height:20px;margin:2px 0 7px}
              .buttons{display:grid;grid-template-columns:1fr 1fr;gap:12px}
              button{min-height:40px;border:0;border-radius:12px;background:#303039;color:white;
              font-size:15px;font-weight:650;touch-action:manipulation;padding:8px 12px}
              button.primary{background:#285fe7}button:active{filter:brightness(1.2)}
              .page-nav{flex:none;display:grid;grid-template-columns:1fr 1fr;gap:8px;margin:10px 0 6px}
              .page-nav button{background:#303039}
              .page-nav button.active{background:#285fe7}
              .pager{flex:1;min-height:0;width:100%;overflow:hidden;touch-action:pan-y}
              .track{display:flex;width:200%;height:100%;align-items:stretch;transition:transform .25s ease}
              .page{display:flex;flex:0 0 50%;flex-direction:column;min-width:0;height:100%;
              min-height:0;padding:0 1px;overflow:hidden}
              .page h2{margin-top:4px}
              input{width:100%;min-height:46px;border:1px solid #454550;border-radius:12px;
              background:#101014;color:white;font:inherit;padding:10px 12px;margin:8px 0}
              .search-wrap{position:relative}
              .suggestions{position:absolute;top:100%;left:0;right:0;z-index:2;display:grid;
              max-height:240px;overflow:auto;border:1px solid #454550;border-radius:12px;
              background:#282830;box-shadow:0 10px 24px #0008}
              .suggestions[hidden]{display:none}
              .suggestions button{border-radius:0;text-align:left;background:transparent;
              border-bottom:1px solid #3b3b44}
              .list{display:grid;gap:9px}
              .results-list{flex:1;min-height:0;overflow-y:auto;overscroll-behavior:contain;
              grid-template-columns:repeat(2,minmax(0,1fr));align-content:start;
              gap:10px;padding:2px 2px 12px;scrollbar-width:thin}
              .queue-list{flex:1;min-height:0;overflow-y:auto;overscroll-behavior:contain;
              align-content:start;padding:2px 2px 12px;scrollbar-width:thin}
              .result-thumb{position:relative;width:100%;height:0;padding-top:56.25%;
              flex:none;overflow:hidden;background:#303039}
              .result-thumb .thumb{position:absolute;top:0;left:0;display:block;
              width:100%;height:100%;max-width:none;object-fit:cover;border-radius:0}
              .item{display:grid;grid-template-columns:88px minmax(0,1fr);gap:12px;
              border:1px solid #34343b;border-radius:12px;padding:10px;background:#222229}
              .item.current{border-color:#75d5ff}
              .thumb{width:88px;height:60px;object-fit:cover;border-radius:8px;align-self:start}
              .item-content{min-width:0}
              .item-title{font-size:14px;line-height:1.4;margin-bottom:9px;overflow-wrap:anywhere}
              .results-list .item{display:flex;flex-direction:column;gap:0;min-width:0;
              min-height:220px;padding:0;overflow:hidden;align-self:stretch}
              .results-list .item-content{display:flex;flex:0 0 auto;flex-direction:column;
              width:100%;min-width:0;padding:8px}
              .results-list .item-title{display:-webkit-box;-webkit-box-orient:vertical;
              -webkit-line-clamp:5;min-height:4.05em;max-height:6.75em;overflow:hidden;
              margin-bottom:8px;font-size:15px;line-height:1.35}
              .results-list .item-actions{margin-top:8px}
              .results-list .item-actions button{width:100%;min-height:42px;
              font-size:14px;color:#75b9ff;background:#303039}
              .item-actions{display:flex;gap:6px}.item-actions button{min-height:34px;flex:1;
              padding:6px;font-size:12px}
              .queue-empty{font-size:14px;color:#aaa}
              #status{flex:none;min-height:0;margin:4px 0;font-size:12px;color:#c3c3cf}
              #status:empty{display:none}
            </style>
            <main>
              <h1>VanPro Remote</h1>
              <p>เชื่อมต่อผ่าน Wi‑Fi เดียวกัน</p>
              <div id="title">กำลังเชื่อมต่อ…</div>
              <div class="buttons">
                <button class="primary" id="toggle">กำลังโหลด</button>
                <button id="next">⏭ เพลงถัดไป</button>
              </div>
              <div id="status"></div>
              <div class="page-nav" role="tablist" aria-label="หน้ารีโมต">
                <button id="search-tab" class="active" type="button" role="tab" aria-selected="true">ค้นหา</button>
                <button id="queue-tab" type="button" role="tab" aria-selected="false">คิวเพลง</button>
              </div>
              <div id="pager" class="pager">
                <div id="track" class="track">
                  <section class="page" aria-label="ค้นหาเพลง">
                    <h2>ค้นหาเพลง</h2>
                    <form id="search-form">
                      <div class="search-wrap">
                        <input id="query" type="search" maxlength="200" placeholder="พิมพ์ชื่อเพลงหรือศิลปิน" required autocomplete="off">
                        <div id="suggestions" class="suggestions" hidden></div>
                      </div>
                      <button class="primary" type="submit">ค้นหา YouTube</button>
                    </form>
                    <div id="results" class="list results-list"></div>
                  </section>
                  <section class="page" aria-label="คิวเพลง">
                    <h2>คิวเพลง</h2>
                    <div id="queue" class="list queue-list"></div>
                  </section>
                </div>
              </div>
            </main>
            <script>
              const token=new URLSearchParams(location.search).get('token');
              const title=document.getElementById('title');
              const toggle=document.getElementById('toggle');
              const status=document.getElementById('status');
              const results=document.getElementById('results');
              const queue=document.getElementById('queue');
              const queryInput=document.getElementById('query');
              const suggestions=document.getElementById('suggestions');
              const pager=document.getElementById('pager');
              const track=document.getElementById('track');
              const searchTab=document.getElementById('search-tab');
              const queueTab=document.getElementById('queue-tab');
              const auth={'Authorization':'Bearer '+token,'Content-Type':'application/json'};
              let suggestionTimer;
              let currentPage=0;
              let currentSearchQuery='';
              let searchItems=[];
              let nextPageToken=null;
              let searchGeneration=0;
              let isLoadingSearch=false;
              async function post(path,payload){
                const r=await fetch(path,{method:'POST',headers:auth,body:JSON.stringify(payload)});
                if(!r.ok)throw new Error('HTTP '+r.status);
                return r.json();
              }
              function makeButton(label,action,primary){
                const b=document.createElement('button');
                b.textContent=label;
                if(primary)b.className='primary';
                b.onclick=action;
                return b;
              }
              function showPage(index){
                currentPage=Math.max(0,Math.min(1,index));
                track.style.transform=currentPage===0?'translateX(0)':'translateX(-50%)';
                searchTab.classList.toggle('active',currentPage===0);
                queueTab.classList.toggle('active',currentPage===1);
                searchTab.setAttribute('aria-selected',String(currentPage===0));
                queueTab.setAttribute('aria-selected',String(currentPage===1));
              }
              searchTab.onclick=()=>showPage(0);
              queueTab.onclick=()=>showPage(1);
              let swipeStart=null;
              pager.addEventListener('touchstart',event=>{
                if(event.touches.length===1){
                  swipeStart={x:event.touches[0].clientX,y:event.touches[0].clientY};
                }
              },{passive:true});
              pager.addEventListener('touchend',event=>{
                if(!swipeStart)return;
                const dx=event.changedTouches[0].clientX-swipeStart.x;
                const dy=event.changedTouches[0].clientY-swipeStart.y;
                if(Math.abs(dx)>55&&Math.abs(dx)>Math.abs(dy)*1.25){
                  showPage(currentPage+(dx<0?1:-1));
                }
                swipeStart=null;
              },{passive:true});
              pager.addEventListener('touchcancel',()=>{swipeStart=null;},{passive:true});
              function showItems(container,items,queueMode,currentIndex){
                container.replaceChildren();
                if(!items.length){
                  if(queueMode){
                    const empty=document.createElement('div');
                    empty.className='queue-empty';
                    empty.textContent='ยังไม่มีเพลงในคิว';
                    container.append(empty);
                  }
                  return;
                }
                items.forEach((item,index)=>{
                  const card=document.createElement('div');
                  card.className='item'+(queueMode&&index===currentIndex?' current':'');
                  if(!queueMode){
                    card.setAttribute('role','button');
                    card.tabIndex=0;
                    card.onclick=()=>command('play',item);
                    card.onkeydown=event=>{
                      if(event.key==='Enter'||event.key===' '){
                        event.preventDefault();
                        command('play',item);
                      }
                    };
                  }
                  const image=document.createElement('img');
                  image.className='thumb';
                  image.alt='';
                  image.loading='lazy';
                  image.src=item.thumbnail||'https://i.ytimg.com/vi/'+encodeURIComponent(item.videoId)+'/mqdefault.jpg';
                  image.onerror=()=>{image.style.visibility='hidden';};
                  const imageContainer=document.createElement('div');
                  imageContainer.className='result-thumb';
                  imageContainer.append(image);
                  const content=document.createElement('div');
                  content.className='item-content';
                  const name=document.createElement('div');
                  name.className='item-title';
                  name.textContent=item.title||'ไม่ทราบชื่อเพลง';
                  content.append(name);
                  const actions=document.createElement('div');
                  actions.className='item-actions';
                  actions.onclick=event=>event.stopPropagation();
                  if(queueMode){
                    if(index===currentIndex){
                      const playing=document.createElement('span');
                      playing.className='queue-empty';
                      playing.textContent='กำลังเล่น';
                      actions.append(playing);
                    }else{
                      actions.append(makeButton('▶ เล่นเพลงนี้',()=>command('playQueue',{index}),true));
                    }
                  }else{
                    actions.append(makeButton('+ เพิ่มเข้าลิสต์',()=>command('enqueue',item),false));
                  }
                  content.append(actions);
                  if(queueMode)card.append(image,content);
                  else card.append(imageContainer,content);
                  container.append(card);
                });
              }
              async function command(name,data={}){
                try{
                  await post('/api/control',Object.assign({command:name},data));
                  status.textContent='ส่งคำสั่งแล้ว';
                  refresh();
                }catch(e){status.textContent='เชื่อมต่อไม่สำเร็จ กรุณาสแกน QR ใหม่';}
              }
              async function runSearch(query,loadMore=false){
                if(!query)return;
                if(loadMore){
                  if(isLoadingSearch||!nextPageToken||query!==currentSearchQuery)return;
                }else{
                  searchGeneration++;
                  currentSearchQuery=query;
                  searchItems=[];
                  nextPageToken=null;
                  results.scrollTop=0;
                  suggestions.replaceChildren();
                  suggestions.hidden=true;
                  results.textContent='กำลังค้นหา…';
                  status.textContent='';
                }
                const generation=searchGeneration;
                const requestedPageToken=loadMore?nextPageToken:null;
                isLoadingSearch=true;
                if(loadMore)status.textContent='กำลังโหลดเพลงเพิ่มเติม…';
                try{
                  const data=await post('/api/search',{query,pageToken:requestedPageToken});
                  if(generation!==searchGeneration)return;
                  const received=data.items||[];
                  if(loadMore){
                    const existingIds=new Set(searchItems.map(item=>item.videoId));
                    searchItems=searchItems.concat(received.filter(item=>!existingIds.has(item.videoId)&&existingIds.add(item.videoId)));
                  }else{
                    searchItems=received;
                  }
                  nextPageToken=data.nextPageToken||null;
                  const scrollTop=results.scrollTop;
                  showItems(results,searchItems,false,-1);
                  if(loadMore)results.scrollTop=scrollTop;
                  status.textContent=data.error||((searchItems.length||nextPageToken)?'':'ไม่พบเพลงที่ค้นหา');
                }catch(e){
                  if(generation===searchGeneration){
                    if(loadMore)nextPageToken=null;
                    else results.replaceChildren();
                    status.textContent='ค้นหาไม่สำเร็จ กรุณาตรวจสอบ API key และการเชื่อมต่อ';
                  }
                }finally{
                  if(generation===searchGeneration)isLoadingSearch=false;
                }
              }
              results.addEventListener('scroll',()=>{
                if(nextPageToken&&currentSearchQuery&&
                  results.scrollTop+results.clientHeight>=results.scrollHeight-200){
                  runSearch(currentSearchQuery,true);
                }
              },{passive:true});
              document.getElementById('search-form').onsubmit=event=>{
                event.preventDefault();
                runSearch(queryInput.value.trim());
              };
              queryInput.oninput=()=>{
                clearTimeout(suggestionTimer);
                const query=queryInput.value.trim();
                if(query.length<2){
                  suggestions.replaceChildren();
                  suggestions.hidden=true;
                  return;
                }
                suggestionTimer=setTimeout(async()=>{
                  try{
                    const data=await post('/api/suggestions',{query});
                    if(queryInput.value.trim()!==query)return;
                    suggestions.replaceChildren();
                    (data.items||[]).forEach(value=>{
                      const option=document.createElement('button');
                      option.type='button';
                      option.textContent=value;
                      option.onclick=()=>{
                        queryInput.value=value;
                        runSearch(value);
                      };
                      suggestions.append(option);
                    });
                    suggestions.hidden=suggestions.childElementCount===0;
                  }catch(e){
                    suggestions.replaceChildren();
                    suggestions.hidden=true;
                  }
                },300);
              };
              async function refresh(){
                try{
                  const r=await fetch('/api/state',{headers:{'Authorization':'Bearer '+token}});
                  if(!r.ok)throw new Error('HTTP '+r.status);
                  const s=await r.json();
                  title.textContent=s.title||'ยังไม่มีเพลงในคิว';
                  toggle.textContent=s.isPlaying?'⏸ หยุดชั่วคราว':'▶ เล่น';
                  showItems(queue,s.queue||[],true,s.currentIndex);
                }catch(e){status.textContent='ไม่พบการเชื่อมต่อกับ VanPro';}
              }
              document.getElementById('toggle').onclick=()=>command('toggle',{});
              document.getElementById('next').onclick=()=>command('next',{});
              refresh();setInterval(refresh,2000);
            </script>
            </html>
        """.trimIndent()
    }
}
