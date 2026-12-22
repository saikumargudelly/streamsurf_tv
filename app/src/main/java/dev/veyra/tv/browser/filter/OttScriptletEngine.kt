package dev.veyra.tv.browser.filter

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.veyra.tv.browser.BuildConfig
import dev.veyra.tv.browser.engine.VeyraWebViewClient
import dev.veyra.tv.browser.storage.BrowserPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap

/**
 * Lazy-loaded, per-origin runner for declarative `json-prune*` scriptlets extracted into
 * `filesDir/filters/ott_scriptlets.json` by [FilterListUpdater].
 *
 * Registers a single [WebViewCompat.addDocumentStartJavaScript] script across all valid
 * extracted origins, tracks handlers in a main-thread-only [WeakHashMap], and actively
 * removes/re-registers handlers when rules or Shield settings change.
 */
object OttScriptletEngine {

    private const val TAG = "OttScriptletEngine"

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val activeHandlers = WeakHashMap<WebView, ScriptHandler>()

    @Volatile
    private var cachedRules: List<ScriptletRuleParser.ScriptletRule>? = null

    @Volatile
    private var cacheLoaded: Boolean = false

    fun register(webView: WebView) {
        val appContext = webView.context.applicationContext
        if (Looper.myLooper() == Looper.getMainLooper()) {
            registerOnMainThread(webView, appContext)
        } else {
            mainHandler.post { registerOnMainThread(webView, appContext) }
        }
    }

    fun invalidate(context: Context) {
        val appContext = context.applicationContext
        cacheLoaded = false
        cachedRules = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            reloadTrackedOnMainThread(appContext)
        } else {
            mainHandler.post { reloadTrackedOnMainThread(appContext) }
        }
    }

    private fun reloadTrackedOnMainThread(appContext: Context) {
        val tracked = activeHandlers.keys.toList()
        for (wv in tracked) {
            removeHandlerForWebView(wv)
        }
        if (!BrowserPreferences.isContentBlockerEnabled(appContext) ||
            !BrowserPreferences.isAutoOttScriptletsEnabled(appContext)
        ) {
            return
        }
        for (wv in tracked) {
            registerOnMainThread(wv, appContext)
        }
    }

    private fun removeHandlerForWebView(webView: WebView) {
        val prev = activeHandlers.remove(webView)
        if (prev != null) {
            try {
                prev.remove()
            } catch (_: Throwable) {}
        }
    }

    private fun registerOnMainThread(webView: WebView, appContext: Context) {
        removeHandlerForWebView(webView)

        if (!BrowserPreferences.isContentBlockerEnabled(appContext) ||
            !BrowserPreferences.isAutoOttScriptletsEnabled(appContext)
        ) {
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            return
        }

        val allRules = loadRulesLazy(appContext)
        if (allRules.isEmpty()) return

        val disabledSites = BrowserPreferences.getDisabledShieldSites(appContext)
        val filtered = filterDisabledRules(allRules, disabledSites)
        if (filtered.isEmpty()) return

        val origins = buildAllowedOrigins(filtered)
        if (origins.isEmpty()) return

        val script = buildRunnerScript(filtered)
        if (script.isEmpty()) return

        if (BuildConfig.DEBUG || VeyraWebViewClient.DEBUG_AD_SKIP) {
            val hostCount = filtered.mapTo(HashSet()) { it.host }.size
            Log.i(TAG, "Registering ${filtered.size} OTT scriptlets across $hostCount hosts (${origins.size} origins)")
        }

        try {
            val handler = WebViewCompat.addDocumentStartJavaScript(webView, script, origins)
            activeHandlers[webView] = handler
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register OTT scriptlets: ${t.message}")
        }
    }

    private fun loadRulesLazy(appContext: Context): List<ScriptletRuleParser.ScriptletRule> {
        cachedRules?.let { if (cacheLoaded) return it }
        val file = FilterListUpdater.getMergedScriptletsFile(appContext)
        val loaded = if (file.isFile && file.length() > 0L) {
            try {
                ScriptletRuleParser.decodeRulesJson(file.readText(Charsets.UTF_8)) ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        cachedRules = loaded
        cacheLoaded = true
        return loaded
    }

    internal fun filterDisabledRules(
        rules: List<ScriptletRuleParser.ScriptletRule>,
        disabledSites: Set<String>
    ): List<ScriptletRuleParser.ScriptletRule> {
        if (disabledSites.isEmpty()) return rules
        return rules.filter { rule ->
            val h = rule.host.lowercase()
            disabledSites.none { site ->
                val s = site.lowercase()
                h == s || h.endsWith(".$s")
            }
        }
    }

    internal fun buildAllowedOrigins(rules: List<ScriptletRuleParser.ScriptletRule>): Set<String> {
        val origins = LinkedHashSet<String>(rules.size * 2)
        for (rule in rules) {
            val h = rule.host.lowercase()
            if (!ScriptletRuleParser.isValidConcreteHostname(h)) continue
            origins.add("https://$h")
            origins.add("https://*.$h")
        }
        return origins
    }

    internal fun buildRunnerScript(rules: List<ScriptletRuleParser.ScriptletRule>): String {
        if (rules.isEmpty()) return ""
        val byHost = LinkedHashMap<String, MutableList<ScriptletRuleParser.ScriptletRule>>()
        for (r in rules) {
            byHost.getOrPut(r.host) { ArrayList() }.add(r)
        }
        val rulesObj = JSONObject()
        for ((host, hostRules) in byHost) {
            val pArr = JSONArray()
            val fArr = JSONArray()
            val xArr = JSONArray()
            for (r in hostRules) {
                val entry = JSONObject()
                entry.put("k", JSONArray(r.paths))
                if (r.obligatoryProps.isNotEmpty()) {
                    entry.put("o", JSONArray(r.obligatoryProps))
                }
                val rootKeys = extractRootKeys(r)
                if (rootKeys.isNotEmpty()) {
                    entry.put("r", JSONArray(rootKeys))
                }
                if (!r.urlMatch.isNullOrEmpty()) {
                    entry.put("u", r.urlMatch)
                    if (r.urlIsRegex) entry.put("re", true)
                }
                when (r.mode) {
                    ScriptletRuleParser.Mode.JSON_PRUNE -> pArr.put(entry)
                    ScriptletRuleParser.Mode.FETCH_RESPONSE -> fArr.put(entry)
                    ScriptletRuleParser.Mode.XHR_RESPONSE -> xArr.put(entry)
                }
            }
            val hostObj = JSONObject()
            if (pArr.length() > 0) hostObj.put("p", pArr)
            if (fArr.length() > 0) hostObj.put("f", fArr)
            if (xArr.length() > 0) hostObj.put("x", xArr)
            if (hostObj.length() > 0) {
                rulesObj.put(host, hostObj)
            }
        }
        if (rulesObj.length() == 0) return ""
        return RUNNER_TEMPLATE.replace("__RULES_JSON__", rulesObj.toString())
    }

    private fun extractRootKeys(rule: ScriptletRuleParser.ScriptletRule): List<String> {
        val keys = LinkedHashSet<String>()
        val sourceList = if (rule.obligatoryProps.isNotEmpty()) rule.obligatoryProps else rule.paths
        for (path in sourceList) {
            val firstSeg = path.substringBefore('.')
            if (firstSeg.isNotEmpty() &&
                firstSeg != "*" &&
                firstSeg != "[]" &&
                firstSeg != "[-]" &&
                firstSeg != "{-}"
            ) {
                keys.add(firstSeg)
            }
        }
        return keys.toList()
    }

    private val RUNNER_TEMPLATE = """
(function(){try{
if(window.__ssDynScriptlets)return;window.__ssDynScriptlets=1;
var RULES=__RULES_JSON__;
var h=(location.hostname||'').toLowerCase(),R=null;
while(h){
  if(Object.prototype.hasOwnProperty.call(RULES,h)){R=RULES[h];break;}
  var d=h.indexOf('.');if(d===-1)break;h=h.slice(d+1);
}
if(!R)return;
function matchUrl(u,rule){
  if(!rule.u)return true;
  if(!u)return false;
  var s=String(u);
  if(rule.re){try{return new RegExp(rule.u,'i').test(s);}catch(e){return false;}}
  return s.indexOf(rule.u)!==-1;
}
function hasPath(obj,segs,idx){
  if(obj===null||typeof obj!=='object')return false;
  if(idx>=segs.length)return true;
  var seg=segs[idx];
  if(seg==='[]'||seg==='[-]'||seg==='*'){
    if(Array.isArray(obj)){
      for(var i=0;i<obj.length;i++){if(hasPath(obj[i],segs,idx+1))return true;}
      return false;
    }
    if(seg==='*'){
      var ks=Object.keys(obj);
      for(var j=0;j<ks.length;j++){if(hasPath(obj[ks[j]],segs,idx+1))return true;}
    }
    return false;
  }
  if(seg==='{-}'){
    var ok=Object.keys(obj);
    for(var m=0;m<ok.length;m++){if(hasPath(obj[ok[m]],segs,idx+1))return true;}
    return false;
  }
  if(!Object.prototype.hasOwnProperty.call(obj,seg))return false;
  return idx+1>=segs.length?true:hasPath(obj[seg],segs,idx+1);
}
function prunePath(obj,segs,idx){
  if(obj===null||typeof obj!=='object'||idx>=segs.length)return;
  var seg=segs[idx],last=idx===segs.length-1;
  if(seg==='[-]'){
    if(!Array.isArray(obj))return;
    for(var i=obj.length-1;i>=0;i--){
      if(last){try{obj.splice(i,1);}catch(e){}}
      else{prunePath(obj[i],segs,idx+1);}
    }
    return;
  }
  if(seg==='{-}'){
    if(Array.isArray(obj))return;
    var ks=Object.keys(obj);
    for(var j=0;j<ks.length;j++){
      if(last){try{delete obj[ks[j]];}catch(e){}}
      else{prunePath(obj[ks[j]],segs,idx+1);}
    }
    return;
  }
  if(seg==='[]'||seg==='*'){
    if(Array.isArray(obj)){
      for(var a=0;a<obj.length;a++){
        if(!last)prunePath(obj[a],segs,idx+1);
      }
      return;
    }
    if(seg==='*'){
      var ak=Object.keys(obj);
      for(var b=0;b<ak.length;b++){
        if(last){try{delete obj[ak[b]];}catch(e){}}
        else{prunePath(obj[ak[b]],segs,idx+1);}
      }
    }
    return;
  }
  if(!Object.prototype.hasOwnProperty.call(obj,seg))return;
  if(last){try{delete obj[seg];}catch(e){}}
  else{prunePath(obj[seg],segs,idx+1);}
}
function applyRules(obj,rules,url){
  if(!obj||typeof obj!=='object'||!rules||!rules.length)return obj;
  for(var i=0;i<rules.length;i++){
    var rule=rules[i];
    if(url!==undefined&&!matchUrl(url,rule))continue;
    var ob=rule.o,ok=true;
    if(ob&&ob.length){
      for(var j=0;j<ob.length;j++){
        if(!hasPath(obj,ob[j].split('.'),0)){ok=false;break;}
      }
    }
    if(!ok)continue;
    var ks=rule.k;
    for(var m=0;m<ks.length;m++){prunePath(obj,ks[m].split('.'),0);}
  }
  return obj;
}
if(R.p&&R.p.length){
  var origParse=JSON.parse;
  JSON.parse=function(text,reviver){
    var res=origParse.call(this,text,reviver);
    try{
      if(typeof text!=='string'||!res||typeof res!=='object')return res;
      var matched=[];
      for(var i=0;i<R.p.length;i++){
        var r=R.p[i],rk=r.r;
        if(!rk||!rk.length){matched.push(r);continue;}
        for(var j=0;j<rk.length;j++){if(text.indexOf(rk[j])!==-1){matched.push(r);break;}}
      }
      if(matched.length)applyRules(res,matched,undefined);
    }catch(e){}
    return res;
  };
}
if(R.f&&R.f.length&&typeof window.fetch==='function'){
  var origFetch=window.fetch;
  window.fetch=function(input,init){
    var reqUrl=(input&&typeof input==='object'&&input.url)?input.url:String(input||'');
    return origFetch.apply(this,arguments).then(function(resp){
      try{
        if(!resp||!resp.ok)return resp;
        var ct=(resp.headers&&resp.headers.get('content-type'))||'';
        if(ct&&ct.toLowerCase().indexOf('json')===-1)return resp;
        var cand=[];
        for(var i=0;i<R.f.length;i++){if(matchUrl(reqUrl,R.f[i]))cand.push(R.f[i]);}
        if(!cand.length)return resp;
        return resp.clone().text().then(function(txt){
          try{
            var data=JSON.parse(txt);
            applyRules(data,cand,reqUrl);
            var h2=new Headers(resp.headers);
            h2.delete('content-length');
            h2.delete('content-encoding');
            return new Response(JSON.stringify(data),{status:resp.status,statusText:resp.statusText,headers:h2});
          }catch(e){return resp;}
        },function(){return resp;});
      }catch(e){return resp;}
    });
  };
}
if(R.x&&R.x.length&&typeof XMLHttpRequest!=='undefined'){
  var XP=XMLHttpRequest.prototype,origOpen=XP.open,origSend=XP.send;
  XP.open=function(m,u){
    this.__ssUrl=u?String(u):'';
    this.__ssPruned=false;
    return origOpen.apply(this,arguments);
  };
  XP.send=function(){
    var xhr=this,u=xhr.__ssUrl||'';
    var cand=[];
    for(var i=0;i<R.x.length;i++){if(matchUrl(u,R.x[i]))cand.push(R.x[i]);}
    if(cand.length){
      xhr.addEventListener('readystatechange',function(){
        try{
          if(xhr.readyState!==4||xhr.__ssPruned||xhr.status<200||xhr.status>=300)return;
          var rt=xhr.responseType;
          if(rt&&rt!=='text'&&rt!=='json')return;
          xhr.__ssPruned=true;
          var raw=rt==='json'?xhr.response:xhr.responseText;
          var parsed=(typeof raw==='string')?JSON.parse(raw):raw;
          if(!parsed||typeof parsed!=='object')return;
          applyRules(parsed,cand,u);
          var outStr=JSON.stringify(parsed);
          Object.defineProperty(xhr,'responseText',{configurable:true,get:function(){return outStr;}});
          Object.defineProperty(xhr,'response',{configurable:true,get:function(){return rt==='json'?parsed:outStr;}});
        }catch(e){}
      });
    }
    return origSend.apply(this,arguments);
  };
}
}catch(e){}})();
""".trimIndent()
}
