package com.daeri.manager

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * 독립형 행정구역 지도 미리보기.
 * 기존 자동화/콜 분석 로직과 분리된 화면이다.
 */
class AdministrativeAreaMapDialog(context: Context) : Dialog(context) {

    private val appContext = context
    private var mapWebView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window?.setBackgroundDrawableResource(android.R.color.white)
        window?.statusBarColor = Color.rgb(24, 39, 58)

        val webView = WebView(appContext).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            loadDataWithBaseURL(
                "https://map-preview.daeri.local/",
                MAP_HTML,
                "text/html",
                "UTF-8",
                null
            )
        }
        mapWebView = webView
        setContentView(
            webView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    override fun show() {
        super.show()
        window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    override fun dismiss() {
        mapWebView?.stopLoading()
        mapWebView?.loadUrl("about:blank")
        mapWebView?.destroy()
        mapWebView = null
        super.dismiss()
    }

    companion object {
        private val MAP_HTML = """
<!doctype html>
<html lang="ko">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
<title>행정구역 지도</title>
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css">
<style>
*{box-sizing:border-box}
html,body{height:100%;margin:0;font-family:Arial,'Noto Sans KR',sans-serif;color:#182638}
#app{height:100%;display:flex;flex-direction:column;background:#f4f7fb}
header{padding:13px 14px 10px;background:#fff;box-shadow:0 2px 8px #13223818;z-index:500}
h1{font-size:17px;margin:0 0 4px;font-weight:800}
.sub{font-size:11px;color:#65758a;margin-bottom:10px}
.search{display:flex;gap:6px}
input{min-width:0;flex:1;border:1px solid #cbd5e1;border-radius:9px;padding:11px 12px;font-size:14px;outline:none}
input:focus{border-color:#2875d0}
select{min-width:0;flex:1;width:33%;border:1px solid #cbd5e1;border-radius:8px;background:#fff;padding:9px 5px;font-size:12px;color:#243447}
.selectors{display:flex;gap:5px;margin:8px 0}
button{border:0;border-radius:9px;background:#2167bd;color:#fff;padding:0 14px;font-size:13px;font-weight:700}
.search .clear{width:38px;padding:0;background:#eef2f7;color:#526174;font-size:22px;font-weight:500}
#status{font-size:11px;color:#64748b;margin-top:8px;min-height:14px}
#results{display:none;max-height:120px;overflow:auto;margin-top:6px;border:1px solid #e1e7ef;border-radius:8px;background:white}
.result{display:block;width:100%;padding:9px 10px;text-align:left;background:white;color:#25364a;border-radius:0;border-bottom:1px solid #edf1f5;font-weight:500}
#map{flex:1;min-height:0;z-index:1}
footer{font-size:10px;color:#738195;background:#fff;padding:6px 10px;text-align:center}
.leaflet-popup-content{font-size:13px}
</style>
</head>
<body>
<div id="app">
<header>
 <h1>대한민국 행정구역 지도</h1>
 <div class="sub">시·도 → 시·군·구 → 읍·면·동을 선택하면 해당 지역 전체 경계로 이동합니다.</div>
 <div class="selectors">
  <select id="provinceSelect" onchange="onProvinceChange()"><option value="">시·도 선택</option></select>
  <select id="citySelect" onchange="onCityChange()" disabled><option value="">시·군·구 선택</option></select>
  <select id="unitSelect" onchange="onUnitChange()" disabled><option value="">읍·면·동 선택</option></select>
 </div>
 <div class="search">
  <input id="query" placeholder="주소 또는 지역명 검색 (예: 아산시 배방읍 북수리)" />
  <button class="clear" onclick="clearSearch()" aria-label="검색어 초기화">×</button>
  <button onclick="searchArea()">검색</button>
 </div>
 <div id="status">전국 지도를 불러오는 중입니다.</div>
 <div id="results"></div>
</header>
<div id="map"></div>
<footer>기본 지도 © OpenStreetMap · 읍·면·동 경계: VWorld · 법정리 경계: 행안부·통계청 SGIS 기반 가공자료 (CC BY 4.0)</footer>
</div>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<script>
const map=L.map('map',{zoomControl:true}).setView([36.35,127.85],7);
L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{
 maxZoom:19,attribution:'© OpenStreetMap contributors'
}).addTo(map);

const SIDO_URL='https://raw.githubusercontent.com/KnellBalm/kr-admin-geojson/main/ctprvn.geojson';
const SIG_URL='https://raw.githubusercontent.com/KnellBalm/kr-admin-geojson/main/sig.geojson';
const EMD_URL='https://raw.githubusercontent.com/KnellBalm/kr-admin-geojson/main/emd.geojson';
const RI_URLS=['12','26','27','28','31','36','41','43','44','47','48','50','51','52'].map(code=>'https://raw.githubusercontent.com/DevMinGeonPark/mapcn-kr/main/data/ri/'+code+'.json');
let provinceFeatures=[];
let provinceLayer=null;
let cityFeatures=[];
let emdFeatures=null;
let riFeatures=null;
let cityLayer=null;
let emdLayer=null;
let riLayer=null;
let selectedLayer=null;
let unitSelectedLayer=null;
let selectedFeature=null;
let emdLoading=false;
let riLoading=false;

const statusEl=document.getElementById('status');
const resultsEl=document.getElementById('results');
function norm(s){return String(s||'').replace(/\s/g,'').replace(/·/g,'').toLowerCase()}
function propsOf(f){return f&&f.properties?f.properties:{}}
function fullName(f){
 const p=propsOf(f);
 return p.FULL_NM||[p.SIDO_NM,p.SGG_NM,p.EMD_KOR_NM].filter(Boolean).join(' ');
}
function setStatus(s){statusEl.textContent=s}
function supportedRegion(f){
 const p=propsOf(f);
 const sido=String(p.SIDO_NM||'');
 const name=fullName(f);
 return sido.length>0;
}
function styleCity(){return {color:'#2768b2',weight:2.2,opacity:.95,fillColor:'#5b9ce8',fillOpacity:.08}}
function styleEmd(){return {color:'#64748b',weight:1,opacity:.75,fillColor:'#dbeafe',fillOpacity:.10}}
function styleRi(){return {color:'#94a3b8',weight:.8,opacity:.7,fillColor:'#e2e8f0',fillOpacity:.06}}
function selectedStyle(){return {color:'#e33d4f',weight:3,opacity:1,fillColor:'#ff6475',fillOpacity:.38}}
function selectedUnitStyle(){return {color:'#e87916',weight:2.5,opacity:1,fillColor:'#f59e0b',fillOpacity:.48}}

async function loadCityBoundaries(){
 if(cityLayer){return}
 setStatus('전국 시·군·구 경계를 불러오는 중입니다.');
 try{
  const [provinceResponse,response]=await Promise.all([fetch(SIDO_URL),fetch(SIG_URL)]);
  if(!provinceResponse.ok||!response.ok) throw new Error('경계 데이터 응답 오류');
  const [provinceData,data]=await Promise.all([provinceResponse.json(),response.json()]);
  provinceFeatures=provinceData.features||[];
  cityFeatures=(data.features||[]).map(f=>{
   const p=propsOf(f);
   return {...f,properties:{...p,SGG_NM:p.SGG_NM||p.SIG_KOR_NM}};
  }).filter(supportedRegion);
  cityLayer=L.geoJSON({type:'FeatureCollection',features:cityFeatures},{style:styleCity}).addTo(map);
  setStatus('지도 준비 완료 · 전국 시·도 선택 가능'); populateProvinceSelect();
 }catch(e){setStatus('행정구역 경계를 불러오지 못했습니다. 인터넷 연결을 확인해 주세요.')}
}
async function loadEmdBoundaries(){
 if(emdFeatures||emdLoading)return;
 emdLoading=true;
 setStatus('선택 지역의 읍·면·동 경계를 불러오는 중입니다. 처음 한 번은 시간이 걸릴 수 있습니다.');
 try{
  const response=await fetch(EMD_URL);
  if(!response.ok)throw new Error('경계 데이터 응답 오류');
  const data=await response.json();
  emdFeatures=(data.features||[]).filter(supportedRegion);
  if(emdLayer)map.removeLayer(emdLayer);
  emdLayer=L.geoJSON({type:'FeatureCollection',features:emdFeatures},{style:styleEmd}).addTo(map);
  setStatus('읍·면·동 경계 준비 완료 · 시·군·구와 읍·면·동을 선택할 수 있습니다.'); 
 }catch(e){setStatus('상세 경계 다운로드 실패 · 잠시 후 다시 시도해 주세요.')}
 finally{emdLoading=false}
}
async function loadRiBoundaries(){
 if(riLoading)return;
 if(!emdFeatures)await loadEmdBoundaries();
 if(!emdFeatures)return;
 if(riFeatures){
  if(!riLayer)riLayer=L.geoJSON({type:'FeatureCollection',features:riFeatures},{style:styleRi}).addTo(map);
  return;
 }
 riLoading=true;
 setStatus('선택 가능한 지역의 법정리 경계를 불러오는 중입니다.');
 try{
  const responses=await Promise.all(RI_URLS.map(url=>fetch(url)));
  if(responses.some(response=>!response.ok))throw new Error('리 경계 데이터 응답 오류');
  const regionData=await Promise.all(responses.map(response=>response.json()));
  const parentByHjd=new Map();
  emdFeatures.forEach(f=>{
   const p=propsOf(f);
   if(p.HJD_CD)parentByHjd.set(String(p.HJD_CD),p);
  });
  const sggByCode=new Map(cityFeatures.map(f=>[String(propsOf(f).SIG_CD||''),propsOf(f)]));
  riFeatures=regionData.flatMap(data=>data.features||[]).map(f=>{
   const p=propsOf(f);
   const parent=parentByHjd.get(String(p.emd_adm));
   const sgg=sggByCode.get(String(p.sgg));
   const code=String(p.li_cd||'').slice(0,2);
   const sidoByCode={'11':'서울특별시','26':'부산광역시','27':'대구광역시','28':'인천광역시','29':'광주광역시','30':'대전광역시','31':'울산광역시','36':'세종특별자치시','41':'경기도','42':'강원특별자치도','43':'충청북도','44':'충청남도','45':'전북특별자치도','46':'전라남도','47':'경상북도','48':'경상남도','50':'제주특별자치도','46':'전라남도','45':'전북특별자치도'};
   const sido=parent?.SIDO_NM||sidoByCode[code]||'';
   const sggName=parent?.SGG_NM||sgg?.SGG_NM||'';
   const emdName=parent?.HJD_NM||'';
   return {...f,properties:{...p,SIDO_NM:sido,SGG_NM:sggName,EMD_KOR_NM:p.li_nm,RI_NM:p.li_nm,FULL_NM:[sido,sggName,emdName,p.li_nm].filter(Boolean).join(' '),IS_RI:true}};
  }).filter(supportedRegion);
  riLayer=L.geoJSON({type:'FeatureCollection',features:riFeatures},{style:styleRi}).addTo(map);
  setStatus('읍·면·동·리 경계 준비 완료 · 지역명을 검색해 보세요.');
 }catch(e){setStatus('법정리 경계를 불러오지 못했습니다. 인터넷 연결을 확인해 주세요.');}
 finally{riLoading=false;}
}
function fillSelect(select, firstLabel, values){
 select.innerHTML='';
 const first=document.createElement('option');first.value='';first.textContent=firstLabel;select.appendChild(first);
 values.forEach(value=>{const option=document.createElement('option');option.value=value;option.textContent=value;select.appendChild(option)});
}
function populateProvinceSelect(){
 const provinces=provinceFeatures.map(f=>propsOf(f).CTP_KOR_NM).filter(Boolean).sort();
 fillSelect(document.getElementById('provinceSelect'),'시·도 선택',provinces);
}
function onProvinceChange(){
 const province=document.getElementById('provinceSelect').value;
 if(selectedLayer){map.removeLayer(selectedLayer);selectedLayer=null}
 if(unitSelectedLayer){map.removeLayer(unitSelectedLayer);unitSelectedLayer=null}
 if(provinceLayer){map.removeLayer(provinceLayer);provinceLayer=null}
 const citySelect=document.getElementById('citySelect'),unitSelect=document.getElementById('unitSelect');
 fillSelect(citySelect,'시·군·구 선택',[]);fillSelect(unitSelect,'읍·면·동 선택',[]);
 citySelect.disabled=!province;unitSelect.disabled=true;
 if(!province)return;
 const provinceFeature=provinceFeatures.find(f=>propsOf(f).CTP_KOR_NM===province);
 if(provinceFeature){if(provinceLayer)map.removeLayer(provinceLayer);provinceLayer=L.geoJSON(provinceFeature,{style:selectedStyle}).addTo(map);map.fitBounds(provinceLayer.getBounds(),{padding:[24,24]});setStatus(province+' 전체 경계를 표시했습니다.');}
 const cities=[...new Set(cityFeatures.filter(f=>propsOf(f).SIDO_NM===province).map(f=>propsOf(f).SGG_NM).filter(Boolean))].sort();
 fillSelect(citySelect,'시·군·구 선택',cities);
}
async function onCityChange(){
 const province=document.getElementById('provinceSelect').value,city=document.getElementById('citySelect').value;
 const unitSelect=document.getElementById('unitSelect');fillSelect(unitSelect,'읍·면·동 선택',[]);unitSelect.disabled=!city;
 if(!city)return;
 await loadEmdBoundaries();if(!emdFeatures)return;
 const units=[...new Set(emdFeatures.filter(f=>propsOf(f).SIDO_NM===province&&propsOf(f).SGG_NM===city).flatMap(f=>[propsOf(f).HJD_NM,propsOf(f).EMD_KOR_NM]).filter(Boolean))].sort();
 fillSelect(unitSelect,'읍·면·동 선택',units);showCitySelection(province,city);
}
function showCitySelection(province,city){
 const matches=cityFeatures.filter(f=>propsOf(f).SIDO_NM===province&&propsOf(f).SGG_NM===city);
 if(!matches.length)return;
 if(unitSelectedLayer){map.removeLayer(unitSelectedLayer);unitSelectedLayer=null}
 if(selectedLayer){map.removeLayer(selectedLayer);selectedLayer=null}
 if(provinceLayer){map.removeLayer(provinceLayer);provinceLayer=null}
 selectedLayer=L.featureGroup(matches.map(f=>L.geoJSON(f,{style:selectedStyle}))).addTo(map);
 map.fitBounds(selectedLayer.getBounds(),{padding:[24,24]});setStatus(province+' '+city+' 전체 경계를 표시했습니다.');
}
function onUnitChange(){
 const province=document.getElementById('provinceSelect').value,city=document.getElementById('citySelect').value,unit=document.getElementById('unitSelect').value;
 if(!unit){showCitySelection(province,city);return}
 const feature=(emdFeatures||[]).find(f=>propsOf(f).SIDO_NM===province&&propsOf(f).SGG_NM===city&&(propsOf(f).HJD_NM===unit||propsOf(f).EMD_KOR_NM===unit));
 if(!feature)return;
 if(unitSelectedLayer){map.removeLayer(unitSelectedLayer);unitSelectedLayer=null}
 unitSelectedLayer=L.geoJSON(feature,{style:selectedUnitStyle}).addTo(map);
 fitFeature(feature);
 setStatus(province+' '+city+' '+unit+'을(를) 주황색으로 표시했습니다.');
}
function fitFeature(f){
 const layer=L.geoJSON(f);
 const bounds=layer.getBounds();
 if(bounds.isValid())map.fitBounds(bounds,{padding:[28,28],maxZoom:15});
}
function zoomCity(city){
 loadCityBoundaries().then(()=>{
  const matches=cityFeatures.filter(f=>fullName(f).includes(city));
  if(!matches.length){setStatus(city+' 경계를 찾지 못했습니다.');return}
  const group=L.featureGroup(matches.map(f=>L.geoJSON(f,{style:styleCity})));
  map.fitBounds(group.getBounds(),{padding:[22,22]});
  setStatus(city+' 경계를 표시했습니다.');
 });
}
function resetMap(){
 if(selectedLayer){map.removeLayer(selectedLayer);selectedLayer=null}
 if(unitSelectedLayer){map.removeLayer(unitSelectedLayer);unitSelectedLayer=null}
 if(emdLayer){map.removeLayer(emdLayer);emdLayer=null}
 if(riLayer){map.removeLayer(riLayer);riLayer=null}
 selectedFeature=null;
 if(provinceLayer){map.removeLayer(provinceLayer);provinceLayer=null}
 map.setView([36.35,127.85],7);
 resultsEl.style.display='none';
 setStatus('전국 지도를 보고 있습니다.');
}
function showMatches(matches){
 resultsEl.innerHTML='';
 if(!matches.length){resultsEl.style.display='none';setStatus('검색한 구역을 찾지 못했습니다. 시·군·구·읍·면·동·리까지 포함해 검색해 주세요.');return}
 resultsEl.style.display='block';
 matches.slice(0,12).forEach(f=>{
  const b=document.createElement('button');
  b.className='result';b.textContent=fullName(f);
  b.onclick=()=>selectArea(f);
  resultsEl.appendChild(b);
 });
 if(matches.length>12)setStatus('검색 결과 '+matches.length+'개 · 앞의 12개를 표시합니다.');
 else setStatus('검색 결과 '+matches.length+'개');
}
function selectArea(f){
 selectedFeature=f;
 if(unitSelectedLayer){map.removeLayer(unitSelectedLayer);unitSelectedLayer=null}
 if(selectedLayer){map.removeLayer(selectedLayer);selectedLayer=null}
 if(emdLayer)map.removeLayer(emdLayer);
 emdLayer=L.geoJSON({type:'FeatureCollection',features:emdFeatures||[]},{style:styleEmd}).addTo(map);
 selectedLayer=L.geoJSON(f,{style:selectedStyle}).addTo(map);
 fitFeature(f);
 const name=fullName(f);
 selectedLayer.bindPopup('<b>'+name+'</b><br>검색한 법정구역').openPopup();
 resultsEl.style.display='none';
 setStatus('선택 구역: '+name);
}
function clearSearch(){
 document.getElementById('query').value='';
 resultsEl.style.display='none';
 setStatus('검색어를 지웠습니다.');
}
async function searchArea(){
 const q=document.getElementById('query').value.trim();
 if(!q){setStatus('주소나 지역명을 입력해 주세요.');return}
 await loadEmdBoundaries();
 if(!emdFeatures){return}
 await loadRiBoundaries();
 const nq=norm(q);
 let matches=[...emdFeatures,...(riFeatures||[])].filter(f=>norm(fullName(f)).includes(nq));
 if(!matches.length){
  matches=[...emdFeatures,...(riFeatures||[])].filter(f=>{
   const p=propsOf(f);
   return norm(p.EMD_KOR_NM||p.HJD_NM||p.RI_NM||p.li_nm).includes(nq) && supportedRegion(f);
  });
 }
 showMatches(matches);
 if(matches.length===1)selectArea(matches[0]);
}
map.on('zoomend',()=>{
 if(map.getZoom()>=10)loadEmdBoundaries();
});
loadCityBoundaries();
</script>
</body>
</html>
        """.trimIndent()
    }
}
