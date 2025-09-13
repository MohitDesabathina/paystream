'use strict';
const $=id=>document.getElementById(id);
const text=(id,msg)=>{$(id).textContent=msg};
const show=(id,v)=>{$(id).hidden=!v};
const el=(tag,msg,cls)=>{
  const item=document.createElement(tag);
  if(msg!=null)item.textContent=msg;
  if(cls)item.className=cls;
  return item;
};

const value=id=>$(id).value;

const storageKey='paystream.operation.v1';
let dark=false,pending=null;
try{
  dark=localStorage.dark==='true';
  pending=JSON.parse(sessionStorage.getItem(storageKey));
}catch{}
function theme(d){
  document.body.classList.toggle('dark',d);
  text('theme',d?'Light mode':'Dark mode');
}
theme(location.hash==='#dark'||(!location.hash&&dark));
$('theme').onclick=()=>{
  const d=!document.body.classList.contains('dark');
  theme(d);
  try{localStorage.dark=String(d)}catch{}
};


const usd=new Intl.NumberFormat('en-US',{style:'currency',currency:'USD'});
const money=n=>usd.format(n/100);
const size=25;
let offset=0, generation=0, current=[], last='', selected, busy=false, timer;
function notice(message,error=false){
  text('notice',message);
  $('notice').className=error?'warning':'info';
}
function controls(){
  $('create').querySelector('button').disabled=!!pending||busy;
  document.querySelectorAll('#payments button').forEach(b=>b.disabled=!!pending||busy);
  show('recovery',pending&&!busy);
  if(pending)text('attempt','Unconfirmed '+pending.description+'. Retry with the original request ID.');
}
async function api(path,body){
  const response=await fetch('/api'+path,body?{
    method:'POST',headers:{'Content-Type':'application/json','X-Lab':'local'},body:JSON.stringify(body)
  }:{cache:'no-store'});
  if(!response.ok){
    const error=new Error(response.status===409?'Conflict. Check the current state and remaining balance before trying again.':
      'Request failed ('+response.status+'). Check your inputs.');
    error.final=[400,404,409,422].includes(response.status);
    throw error;
  }
  return response.json();
}
async function send(request){
  if(busy||pending&&pending!==request)return;
  pending=request;
  busy=true;
  controls();
  try{sessionStorage.setItem(storageKey,JSON.stringify(request))}catch{}
  notice('Sending '+request.description+'…');
  try{
    const result=await api(request.path,request.body);
    pending=null;
    notice(result.state+' · '+result.route+' · '+result.merchant+' · '+money(result.cents));
    if(request.path==='/charge'){
      offset=0;
      $('q').value=$('state').value='';
    }
  }catch(error){
    if(error.final)pending=null;
    notice(error.final?error.message:'No confirmed response. Check your connection.',true);
  }finally{
    if(!pending)try{sessionStorage.removeItem(storageKey)}catch{}
    busy=false;
    controls();
    await refresh();
  }
}
$('retry').onclick=()=>send(pending);
$('create').onsubmit=e=>{
  e.preventDefault();
  const d=Object.fromEntries(new FormData(e.currentTarget));
  d.cents=Number(d.cents);
  send({path:'/charge',body:{...d,key:crypto.randomUUID()},description:'payment of '+money(d.cents)+' for '+d.merchant});
};
function edit(p,review){
  selected=p;
  text('title',review?'Review held payment':'Refund payment');
  const remaining=p.cents-p.refunded;
  text('detail',p.merchant+' · '+money(p.cents)+' · '+p.scenario+' · '+
    (review?'Hold rule '+(p.hold_rule||p.route):money(remaining)+' refundable')+' · '+p.id);
  show('reviewFields',review);
  show('refundField',!review);
  $('decision').disabled=$('reason').disabled=!review;
  $('decision').value=$('reason').value='';
  $('refundCents').disabled=review;
  $('refundCents').max=$('refundCents').value=remaining;
  text('confirm',review?'Confirm decision':'Confirm refund');
  $('action').showModal();
  $(review?'decision':'refundCents').focus();
}
$('cancel').onclick=()=>$('action').close();
$('operation').onsubmit=e=>{
  e.preventDefault();
  const review=selected.state==='HELD';
  const operation=review?'review':'refund';
  const fields=review?{decision:value('decision'),reason:value('reason').trim()}:{cents:Number(value('refundCents'))};
  $('action').close();
  send({path:'/'+selected.id+'/'+operation,body:{...fields,key:crypto.randomUUID(),expectedVersion:selected.version},
    description:(review?fields.decision:'refund '+money(fields.cents))+' for '+selected.id});
};
function payment(p){
  const tr=el('tr');
  tr.dataset.state=p.state;
  tr.title=p.id;
  function cell(label,msg){
    const td=tr.insertCell();
    td.dataset.label=label;
    if(msg!=null)td.textContent=msg;
    return td;
  }
  const info=el('details');
  info.append(el('summary',p.id.slice(0,8)),el('p',p.id+' · '+p.scenario+' · v'+p.version));
  if(p.decision)info.append(el('p',p.hold_rule+' · '+p.decision+' · '+p.reason+' · '+p.reviewed_at));
  cell('Merchant',p.merchant).append(info);
  cell('Amount',money(p.cents));
  cell('State').append(el('span',p.state,'badge '+p.state));
  cell('Route',p.route);
  cell('Refunded',money(p.refunded));
  const action=cell('Action');
  const label={PENDING:'Resolve',HELD:'Review',CAPTURED:'Refund',PARTIAL:'Refund'}[p.state];
  if(!label)action.textContent='—';
  else{
    const b=el('button',label,label.toLowerCase());
    b.setAttribute('aria-label',label+' '+p.merchant+' '+money(p.cents)+' '+p.id.slice(0,8));
    b.onclick=()=>label==='Resolve'?send({path:'/'+p.id+'/callback',body:{},description:'callback for '+p.id}):edit(p,label==='Review');
    action.append(b);
  }
  return tr;
}
function summary(d){
  const s=d.summary;
  text('net','Net settled '+money(d.net));
  const stats=[
    ['Gross captured',money(s.capturedCents),s.count+' payments total'],
    ['Refunded',money(s.refundedCents),money(s.capturedCents-s.refundedCents)+' after refunds'],
    ['Held for review',money(s.heldCents),s.held+' awaiting review',s.held],
    ['Pending callback',money(s.pendingCents),s.pending+' unresolved',s.pending]
  ];
  $('stats').replaceChildren(...stats.map(([title,amount,detail,alert])=>{
    const card=el('section',null,alert?'alert':'');
    card.append(el('small',title),el('b',amount),el('p',detail));
    return card;
  }));
  $('balances').replaceChildren(...[
    ['Ledger',s.ledgerNet],['Acquirer',s.acquirerNet],['Bank',s.bankNet],['Bank minus ledger',s.bankNet-s.ledgerNet]
  ].map(([title,amount])=>{
    const row=el('div');
    row.append(el('dt',title),el('dd',money(amount)));
    return row;
  }));
  text('exposure',s.mismatches+' exceptions across '+s.operations+' operations · '+s.released+' holds released · '+s.rejected+' rejected');
  $('exposure').className=s.reconciled?'info':'warning';
}
async function refresh(){
  const ticket=++generation;
  const filters=new URLSearchParams({offset,limit:size});
  if(value('state'))filters.set('state',value('state'));
  if(value('q').trim())filters.set('q',value('q').trim());
  try{
    const d=await api('?'+filters);
    if(ticket!==generation)return;
    if(offset&&offset>=d.total){offset=0;return refresh()}
    text('health','Kafka '+d.status+' · '+d.pending+' pending');
    summary(d);
    const key=JSON.stringify([filters.toString(),d.items,d.total]);
    if(last===key)return;
    const focus=document.activeElement;
    const previous=focus.closest('#payments tr')?.title;
    const open=new Set([...document.querySelectorAll('#payments details[open]')].map(i=>i.closest('tr').title));
    current=d.items;
    const rows=current.map(payment);
    $('payments').replaceChildren(...rows);
    rows.forEach(r=>r.querySelector('details').open=open.has(r.title));
    if(previous)(rows.find(r=>r.title===previous)?.querySelector(focus.tagName==='BUTTON'?'button':'summary')||$('q')).focus({preventScroll:true});
    show('empty',!current.length);
    text('empty',value('state')||value('q')?'No matching payments.':'No payments yet.');
    text('count',d.total?(offset+1)+'–'+(offset+current.length)+' of '+d.total:'0 payments');
    $('prev').disabled=!offset;
    $('next').disabled=offset+size>=d.total;
    $('export').disabled=!current.length;
    controls();
    last=key;
  }catch{
    if(ticket===generation)text('health','Disconnected · showing last snapshot · retrying');
  }
}
function filter(start){
  clearTimeout(timer);
  offset=start;
  generation++;
  last='';
  $('prev').disabled=$('next').disabled=$('export').disabled=true;
  $('payments').replaceChildren();
  show('empty',true);
  text('empty','Loading activity…');
  timer=setTimeout(refresh,250);
}
$('q').oninput=$('state').onchange=()=>filter(0);
$('prev').onclick=()=>filter(Math.max(0,offset-size));
$('next').onclick=()=>filter(offset+size);
function csv(name,rows){
  const escape=v=>{
    const raw=String(v??'');
    const safe=typeof v==='string'&&/^\s*[+=@-]/.test(raw)?"'"+raw:raw;
    return '"'+safe.replaceAll('"','""')+'"';
  };
  const url=URL.createObjectURL(new Blob([rows.map(r=>r.map(escape).join(',')).join('\r\n')],{type:'text/csv;charset=utf-8'}));
  const link=el('a');
  link.href=url;
  link.download=name+'.csv';
  link.click();
  setTimeout(()=>URL.revokeObjectURL(url),30000);
}
$('export').onclick=()=>{
  const keys=['id','merchant','cents','scenario','state','route','refunded','version','hold_rule','decision','reason','reviewed_at'];
  csv('payments-'+offset,[keys,...current.map(p=>keys.map(k=>p[k]))]);
};
async function simulated(name){
  const res=await fetch('/api/files/'+name,{cache:'no-store'});
  if(!res.ok)throw Error('Simulated file unavailable.');
  return res.text();
}
$('compare').onclick=async()=>{
  $('compare').disabled=true;
  show('exceptions',false);
  $('results').replaceChildren();
  text('differences','Comparing…');
  try{
    const a=$('acq').files[0],b=$('bank').files[0];
    if(!!a!==!!b)throw Error('Choose both files or neither.');
    if(a?.size>8000000||b?.size>8000000)throw Error('Maximum 8 MB per file.');
    const [acquirer,bank]=await Promise.all(a?[a.text(),b.text()]:[simulated('acquirer'),simulated('bank')]);
    const d=await api('/settlement',{acquirer,bank});
    const list=d.differences;
    text('differences',(list.length?list.length+' exceptions · first '+Math.min(50,list.length)+' shown in cents.':'All operations match.')+
      ' '+d.matched+' of '+d.operations+' matched · Ledger '+money(d.ledgerNet)+' · Acquirer '+money(d.acquirerNet)+' · Bank '+money(d.bankNet)+' · '+(a?'Uploaded files':'Simulated files')+' · '+new Date().toLocaleTimeString());
    $('differences').className=list.length?'warning':'info';
    const amounts=values=>values.join(' / ')||'missing';
    for(const x of list.slice(0,50)){
      $('results').append(el('p',x.operation+'\nLedger '+amounts(x.ledger)+' · Acquirer '+amounts(x.acquirer)+' · Bank '+amounts(x.bank)));
    }
    $('results').tabIndex=list.length?0:-1;
    show('exceptions',list.length);
    $('exceptions').onclick=()=>csv('exceptions',[['operation','ledger_cents','acquirer_cents','bank_cents'],
      ...list.map(x=>[x.operation,...[x.ledger,x.acquirer,x.bank].map(amounts)])]);
  }catch(error){
    text('differences',error.message);
    $('differences').className='warning';
  }finally{$('compare').disabled=false}
};
controls();
async function poll(){await refresh();setTimeout(poll,2500)}
poll();
