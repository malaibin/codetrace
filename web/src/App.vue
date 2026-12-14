<script setup lang="ts">
import {ref,computed,onMounted,onUnmounted} from 'vue'
import {Activity, ArrowUpRight, ArrowRight, BookOpen, Search, Check, CircleAlert, Plane, Radio, History, GitBranch, Send, FlaskConical, ChevronRight, Inbox, Database, Waypoints, ClipboardCheck, Clock3} from 'lucide-vue-next'
type Row=Record<string,any>
const nav=[['desk','诊断工作台',Activity],['events','事件中心',Radio],['knowledge','知识库',BookOpen]] as const
const labUrl=(import.meta as any).env?.VITE_LAB_URL||'http://127.0.0.1:18081'
const mailUrl=(import.meta as any).env?.VITE_MAIL_URL||'http://127.0.0.1:18025'
const page=ref(location.hash.slice(1)||'desk'),overview=ref<Row>({orders:[],tasks:[],incidents:[],cards:[],subscriptions:[]})
const selected=ref<Row>(),q=ref(''),searchText=ref(''),matches=ref<Row[]>(),warning=ref(''),tip=ref('')
const section=ref('证据'),mode=ref('full'),busy=ref(false),mail=ref(''),follow=ref(false)
const report=computed(()=>selected.value?.report)
const states:Record<string,string>={ISSUED:'已出票',PAID:'待出票',ISSUE_UNKNOWN:'结果未知',ISSUE_FAILED:'出票失败',CREATED:'已创建',complete:'已完成',failed:'失败',queued:'排队',running:'调查中',expired:'超时',ready:'可检索',withdrawn:'已撤回',pending:'处理中',sent:'已发送',unknown:'待确认'}
const names:Record<string,string>={order:'订单',payment:'支付',ticket:'出票'}
const active=computed(()=>overview.value.incidents.filter((i:Row)=>i.status==='active').length)
const clock=(sec:number)=>new Date(sec*1000).toLocaleTimeString('zh-CN',{hour12:false,timeZone:'Asia/Shanghai'})
const minute=(ts:number)=>new Date(ts*1000).toLocaleString('zh-CN',{hour12:false,timeZone:'Asia/Shanghai'})
const candidates=computed(()=>overview.value.orders.filter((o:Row,i:number,arr:Row[])=>i===arr.findIndex(t=>t.state===o.state)))
let timer:number,refreshing=false
function navigate(to:string){location.hash=to;page.value=to}
async function api(path:string,body?:Row){
 const res=await fetch('/api/'+path,body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:{})
 if(!res.ok){const err=await res.json().catch(()=>({}));throw Error(typeof err.detail==='string'?err.detail:'请求失败，请检查输入和服务状态')}
 return res.json()
}
async function refresh(){
 if(refreshing)return
 refreshing=true
 try{
   overview.value=await api('overview')
   const id=selected.value?.id
   if(id && !report.value){const item=await api('diagnoses/'+id);if(id===selected.value?.id)selected.value=item}
   warning.value=''
 }catch{warning.value='平台暂时不可达，正在重连'}finally{refreshing=false}
}
async function act(fn:()=>Promise<void>){
 try{busy.value=true;tip.value='';await fn();await refresh()}
 catch(e){tip.value=String(e).replace('Error: ','')}finally{busy.value=false}
}
async function open(id:number){
 navigate('desk');section.value='证据';follow.value=false
 selected.value=await api('diagnoses/'+id)
}
function ask(id?:string){
 const text=id?'订单 '+id+' 已扣款，请核实出票结果与影响范围':q.value.trim()
 if(!text)return
 act(async()=>{const r=await api('diagnoses',{question:text,mode:mode.value,parent:follow.value?selected.value?.id:null});q.value='';await open(r.id)})
}
function save(){
 act(async()=>{await api('diagnoses/'+selected.value?.id+'/feedback',{reviewer:'本地值班员'});tip.value='已提交审核结果，等待向量索引'})
}
function edit(c:Row,action:string){
 if(action==='withdraw'&&!confirm('撤回这条知识？撤回后将停止召回。'))return
 const cause=action==='correct'?prompt('请填写根因类型 · timeout / skip / slow / pool',c.cause):undefined
 if(action==='correct'&&!cause)return
 act(async()=>{await api('knowledge/'+c.id+'/revisions',{action,cause});matches.value=undefined;tip.value='记录已更新'})
}
function find(){act(async()=>{matches.value=searchText.value.trim()?await api('knowledge/search',{text:searchText.value}):undefined})}
function subscribe(recipient:string,enabled:boolean){act(async()=>{await api('subscriptions',{recipient,enabled});mail.value=''})}
function sync(){page.value=location.hash.slice(1)||'desk'}
onMounted(async()=>{
 addEventListener('hashchange',sync);await refresh()
 const oid=new URLSearchParams(location.search).get('order')
 if(oid)q.value='订单 '+oid+' 已支付，请核实出票情况'
 else if(overview.value.tasks.length)selected.value=await api('diagnoses/'+overview.value.tasks[0].id)
 timer=window.setInterval(refresh,2000)
})
onUnmounted(()=>{removeEventListener('hashchange',sync);clearInterval(timer)})
</script>
<template>
<header><div class="wrap bar"><strong class="brand"><span class="logo"><Plane :size="21" fill="currentColor"/></span>CodeTrace</strong>
<nav><a v-for="[id,title,icon] in nav" :key="id" :href="'#'+id" @click.prevent="navigate(id)" :class="{on:page===id}"><component :is="icon" :size="17"/>{{title}}<b v-if="id==='events'&&active">{{active}}</b></a></nav>
<a class="lab" :href="labUrl" target="_blank"><FlaskConical :size="16"/>靶场控制台<ArrowUpRight :size="14"/></a></div></header>
<main class="wrap">
<div class="context"><span><i :class="{off:!overview.db}"></i> 本机靶场　 /　 航空零售　 /　 支付与出票</span>
<span class="flex"><Database :size="14"/>{{overview.vector?'向量库已连接':'向量库不可用'}}　·　{{overview.model||'规则模式 · 未配置模型'}}</span></div>
<div v-if="warning||tip" class="note">{{warning||tip}} <button v-if="tip" @click="tip=''">知道了</button></div>
<template v-if="page==='desk'">
<section class="hero">
<svg viewBox="0 0 500 145" class="map"><g stroke="currentColor" fill="none"><circle v-for="n in 8" :key="n" cx="385" cy="62" :r="n*27"/><path d="M10 133Q188 -28 383 63T580 20" stroke-dasharray="5 5" stroke-width="2"/></g><circle cx="385" cy="62" r="5" fill="#f9c85c"/></svg>
<Plane class="plane" :size="36" fill="currentColor"/>
<div class="eyebrow">FLIGHT OPERATIONS　 /　 DIAGNOSTICS</div><h1>订单故障诊断</h1>
<form class="ask" @submit.prevent="ask()"><Search :size="19"/><input aria-label="工单问题" v-model="q" placeholder="输入 HO 订单号或粘贴包含订单号的工单…">
<select v-model="mode" aria-label="诊断模式"><option value="full">完整调查</option><option value="ai">关闭知识</option><option value="rules">仅规则</option></select>
<button class="primary" :disabled="busy||!q.trim()"><Send :size="16"/>开始诊断</button></form>
<div class="samples"><label v-if="selected"><input type="checkbox" v-model="follow"> 追问 #{{selected.id}}</label><span>最近样本</span><button v-for="o in candidates" :key="o.oid" @click="ask(o.oid)">{{states[o.state]}} · {{o.oid.slice(-6)}} <ArrowRight :size="12"/></button></div>
</section>
<div class="grid">
<aside class="panel"><h3><History/>调查记录<span>{{overview.tasks.length}}</span></h3>
<p v-if="!overview.tasks.length" class="empty">从上方样本开始一次诊断</p>
<button v-for="t in overview.tasks" :key="t.id" class="record" :class="{picked:selected?.id===t.id}" @click="act(()=>open(t.id))">
<div><b>{{t.incident?'监控事件':'工单'}} #{{t.id}}</b><small>{{clock(t.created)}}</small></div>
<code>{{t.oid}}</code><div><em :class="{ok:t.status==='complete'}">{{states[t.status]}}</em><ChevronRight :size="15"/></div></button></aside>
<article class="panel" v-if="selected">
<h3><ClipboardCheck/>调查报告 #{{selected.id}}<span>{{minute(selected.created)}}</span></h3>
<div class="question">{{selected.question}}</div>
<template v-if="report">
<div class="result" :class="{safe:report.cause==='normal'}">
<div class="eyebrow">{{report.owner||'待复核'}}　·　{{report.mode}}　·　{{report.ms}} ms</div>
<h2>{{report.title}}</h2><p>{{report.action}}</p>
<div v-for="n in report.notes" :key="n" class="muted">{{n}}</div>
<button v-if="!['unknown','normal'].includes(report.cause)" @click="save" :disabled="busy||overview.cards.some((c:Row)=>c.task===selected?.id&&c.state!=='withdrawn')"><Check :size="14"/>确认根因并入库</button>
</div>
<div v-if="report.order" class="chain"><div v-for="[name,value] in [['支付',report.order.payment],['订单',report.order.state],['出票侧',report.order.number||'未见票号']]" :key="name"><small>{{name}}</small><strong>{{value||'未采集'}}</strong></div></div>
<div class="tabs"><button v-for="t in ['证据','调用链','代码变更','知识引用','调查步骤']" :key="t" :class="{current:section===t}" @click="section=t">{{t}}</button></div>
<div v-if="section==='证据'" class="body">
<template v-if="report.metrics?.pending?.length"><b>出票连接等待线程</b><div class="chart"><div v-for="[t,n] in report.metrics.pending" :key="t" :style="{height:Math.max(2,70*n/Math.max(1,...report.metrics.pending.map((v:number[])=>v[1])))+'px'}" :title="clock(t)+' · '+n"></div></div></template>
<div class="evidence" v-for="e in report.evidence" :key="e.id"><code>{{e.id}}</code><div><b>{{e.source}}</b><pre :class="{diff:e.source==='Policy.java'}">{{e.text}}</pre></div></div></div>
<div v-if="section==='调用链'" class="body">
<p class="mono">Trace　{{report.order?.trace}}</p>
<div v-for="r in report.trace" :key="r.ts+r.event" class="line"><small>{{clock(r.ts/1000)}}</small><b>{{names[r.service]}}</b><div>{{r.event}} · {{r.detail}}<br><small>{{r.parent}} → {{r.span}}　@{{r.sha.slice(0,8)}}</small></div><code>{{r.ms}} ms</code></div></div>
<div v-if="section==='代码变更'" class="body"><p class="flex"><GitBranch :size="17"/>Policy.java · {{report.release?.instance}}</p><pre class="diff">{{report.release?.diff||'本次未发现可核验的变更'}}</pre></div>
<div v-if="section==='知识引用'" class="body"><p v-if="!report.cards.length">本次没有可用的历史案例</p><div v-for="c in report.cards" :key="c.id" class="card"><b>K{{c.id}}　{{c.title}}</b><p>相似度 {{c.score}} · {{c.verdict}}</p><small>排除条件　{{c.exclusions}}</small></div></div>
</template>
<div v-if="section==='调查步骤'||!report" class="body"><p v-if="!report">正在调查…</p><div v-for="s in selected.steps" :key="s.id" class="line"><Clock3 :size="15"/><code>{{s.tool}}</code><span>{{s.detail}}</span><small>{{s.ms}} ms</small></div></div>
</article>
<article v-else class="panel empty"><Waypoints :size="42"/><h2>选择一笔订单开始调查</h2><p>这里将展示支付、出票和运行版本证据。</p></article>
</div></template>
<template v-else-if="page==='events'">
<div class="title"><h1>事件中心</h1><a :href="mailUrl" target="_blank" class="primary"><Inbox :size="16"/>通知邮箱</a></div>
<div class="panel body"><h3><Radio/>告警订阅</h3><form @submit.prevent="subscribe(mail,true)" class="ask"><input required type="email" placeholder="订阅地址，如 ops@example.invalid" v-model="mail"><button class="primary">添加订阅</button></form><div class="samples dark"><button v-for="sub in overview.subscriptions" :key="sub.recipient" @click="subscribe(sub.recipient,!sub.enabled)">{{sub.recipient}} · {{sub.enabled?'停用':'启用'}}</button></div></div>
<p v-if="!overview.incidents.length" class="empty">暂无事件，可从靶场控制台发起连接池实验。</p>
<article class="panel body" v-for="i in overview.incidents" :key="i.id">
<h3><CircleAlert/>事件 #{{i.id}} · {{i.status==='active'?'告警中':i.reviewed?'业务已复核':'技术已恢复，待对账'}}<span>{{minute(i.opened)}}</span></h3>
<div class="line" v-for="a in i.alerts" :key="a.key"><b>{{names[a.service]}}</b><code>{{a.name}}</code><em>{{a.status}}</em><small>投递 {{a.count}} 次</small></div>
<p v-for="m in i.notices" :key="m.phase+m.recipient">{{m.phase}} · {{m.recipient}} · {{states[m.status]}}</p>
<button class="primary" v-for="t in i.tasks" :key="t.id" @click="act(()=>open(t.id))">查看报告 #{{t.id}}</button>
<button v-if="i.status==='recovered'&&!i.reviewed" @click="act(()=>api('incidents/'+i.id+'/review',{}))">确认已核对存量订单</button></article>
</template>
<template v-else><h1>知识库</h1><form class="ask" @submit.prevent="find"><Search :size="18"/><input placeholder="按现象搜索已审核案例，清空后查看全部" v-model="searchText"><button class="primary">语义检索</button></form>
<p class="empty" v-if="!(matches||overview.cards).length">暂无匹配案例</p>
<article class="panel body" v-for="c in matches||overview.cards" :key="c.id">
<h3><BookOpen/>K{{c.id}} · {{c.title}}<span>{{states[c.state]}} {{c.score}}</span></h3>
<p>{{c.symptom}}</p><pre>{{c.path.split(',').join(' → ')}}</pre>
<p>排除条件　{{c.exclusions}}</p><small>{{c.reviewer}} · {{minute(c.created)}}</small>
<div class="actions"><button @click="act(()=>open(c.task))">原报告 #{{c.task}}</button><template v-if="c.state!=='withdrawn'"><button @click="edit(c,'correct')">修订</button><button v-if="c.state==='failed'" @click="edit(c,'retry')">重新索引</button><button @click="edit(c,'withdraw')">撤回</button></template></div></article>
</template>
</main>
</template>
