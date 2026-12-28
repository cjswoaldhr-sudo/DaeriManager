package com.daeri.manager

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient

/** 전국 시·도·시군구·읍면동·법정리 이름을 조회하는 사전 화면 */
class AdministrativeAreaDictionaryDialog(context: Context) : Dialog(context) {
    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setBackgroundDrawableResource(android.R.color.white)
        window?.statusBarColor = Color.rgb(24, 39, 58)
        val view = WebView(context).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            loadDataWithBaseURL("https://dictionary-preview.daeri.local/", HTML, "text/html", "UTF-8", null)
        }
        webView = view
        setContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun show() {
        super.show()
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun dismiss() {
        webView?.stopLoading()
        webView?.loadUrl("about:blank")
        webView?.destroy()
        webView = null
        super.dismiss()
    }

    companion object {
        private val HTML = """
<!doctype html><html lang="ko"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>
*{box-sizing:border-box}body{margin:0;font-family:Arial,'Noto Sans KR',sans-serif;color:#182638;background:#f4f7fb}
header{position:sticky;top:0;background:#fff;padding:14px;box-shadow:0 2px 8px #13223818;z-index:2}
h1{font-size:18px;margin:0 0 6px}p{font-size:12px;color:#64748b;margin:0 0 10px}
input{width:100%;padding:11px;border:1px solid #cbd5e1;border-radius:9px;font-size:14px}
#status{font-size:11px;color:#64748b;margin-top:8px}
#list{padding:10px 12px 24px}.province{background:#2457a6;color:white;padding:9px 11px;border-radius:8px;font-weight:800;margin:10px 0 5px}
.city{background:#e5edf8;padding:7px 11px;font-weight:700;color:#243447;margin-top:5px}
.entry{background:white;padding:7px 12px 7px 20px;border-bottom:1px solid #edf1f5;font-size:13px}
.kind{color:#718096;font-size:11px;margin-left:5px}
.empty{padding:20px;text-align:center;color:#64748b;font-size:13px}
</style></head><body>
<header><h1>전국 행정구역 이름보기</h1>
<p>전국 시·도부터 시·군·구, 읍·면·동, 법정리까지 검색할 수 있습니다.</p>
<input id="q" placeholder="지역명 검색 (예: 광명시, 철산동, 북수리)" oninput="render()">
<div id="status">전국 행정구역 자료를 불러오는 중입니다.</div></header>
<div id="list"></div>
<script>
const codes=['12','26','27','28','31','36','41','43','44','47','48','50','51','52'];
const sidoNames={'26':'부산광역시','27':'대구광역시','28':'인천광역시','31':'울산광역시','36':'세종특별자치시','41':'경기도','43':'충청북도','44':'충청남도','46':'전라남도','47':'경상북도','48':'경상남도','50':'제주특별자치도','51':'경기도','52':'충청남도'};
let entries=[],ready=false;
const norm=s=>String(s||'').replace(/\s/g,'').toLowerCase();
function add(path,kind){if(path&&path.trim())entries.push({path,kind})}
async function load(){
 try{
  const [sigRes,emdRes]=await Promise.all([
   fetch('https://raw.githubusercontent.com/KnellBalm/kr-admin-geojson/main/sig.geojson'),
   fetch('https://raw.githubusercontent.com/KnellBalm/kr-admin-geojson/main/emd.geojson')
  ]);
  if(!sigRes.ok||!emdRes.ok)throw new Error('행정구역 자료 오류');
  const [sig,emd]=await Promise.all([sigRes.json(),emdRes.json()]);
  const parent=new Map();
  (emd.features||[]).forEach(f=>{
   const p=f.properties||{},sido=p.SIDO_NM||'',sgg=p.SGG_NM||'',unit=p.HJD_NM||p.EMD_KOR_NM||'';
   const path=[sido,sgg,unit].filter(Boolean).join(' ');
   if(p.HJD_CD)parent.set(String(p.HJD_CD),{sido,sgg,unit,path});
   if(unit)add(path,unit.endsWith('읍')?'읍':unit.endsWith('면')?'면':'행정동');
   const legalUnit=p.EMD_KOR_NM||'';
   if(legalUnit&&legalUnit!==unit)add([sido,sgg,legalUnit].filter(Boolean).join(' '),'법정동');
  });
  (sig.features||[]).forEach(f=>{
   const p=f.properties||{};add([p.SIDO_NM,p.SGG_NM].filter(Boolean).join(' '),'시·군·구');
  });
  const riResponses=await Promise.all(codes.map(code=>fetch('https://raw.githubusercontent.com/DevMinGeonPark/mapcn-kr/main/data/ri/'+code+'.json')));
  const riData=await Promise.all(riResponses.map(async r=>r.ok?await r.json():{features:[]}));
  riData.forEach((data,index)=>(data.features||[]).forEach(f=>{
   const p=f.properties||{},par=parent.get(String(p.emd_adm));
   const sido=(par&&par.sido)||sidoNames[String(p.li_cd||'').slice(0,2)]||'';
   const path=[sido,par&&par.sgg,par&&par.unit,p.li_nm].filter(Boolean).join(' ');
   add(path,'리');
  }));
  entries=[...new Map(entries.map(e=>[e.path+'|'+e.kind,e])).values()].sort((a,b)=>a.path.localeCompare(b.path,'ko'));
  ready=true;document.getElementById('status').textContent='검색 가능한 행정구역 '+entries.length.toLocaleString()+'개';render();
 }catch(e){document.getElementById('status').textContent='자료를 불러오지 못했습니다. 인터넷 연결을 확인해 주세요.'}
}
function render(){
 const q=norm(document.getElementById('q').value),list=document.getElementById('list');list.innerHTML='';
 const filtered=entries.filter(e=>!q||norm(e.path).includes(q));
 document.getElementById('status').textContent=ready?'검색 결과 '+filtered.length.toLocaleString()+'개 / 전체 '+entries.length.toLocaleString()+'개':'자료를 불러오는 중입니다.';
 let lastSido='',lastCity='';
 filtered.slice(0,2500).forEach(e=>{
  const parts=e.path.split(' '),sido=parts[0]||'',city=parts[1]||'';
  if(sido!==lastSido){const h=document.createElement('div');h.className='province';h.textContent=sido;list.appendChild(h);lastSido=sido;lastCity=''}
  if(city&&city!==lastCity){const h=document.createElement('div');h.className='city';h.textContent=city;list.appendChild(h);lastCity=city}
  const row=document.createElement('div');row.className='entry';row.textContent=parts.slice(2).join(' ')||city;
  const kind=document.createElement('span');kind.className='kind';kind.textContent='['+e.kind+']';row.appendChild(kind);list.appendChild(row);
 });
 if(!filtered.length){const empty=document.createElement('div');empty.className='empty';empty.textContent='검색 결과가 없습니다.';list.appendChild(empty)}
}
load();
</script></body></html>
        """.trimIndent()
    }
}
