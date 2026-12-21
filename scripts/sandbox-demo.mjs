import {readFile,writeFile,mkdir,rename,open,unlink} from 'node:fs/promises'
import {resolve,dirname,sep} from 'node:path'
import {createHash,randomUUID} from 'node:crypto'
import {pathToFileURL} from 'node:url'

const sha=data=>createHash('sha256').update(data).digest('hex')
export const stable=value=>JSON.stringify(value,(_k,v)=>v && typeof v==='object' && !Array.isArray(v)?Object.fromEntries(Object.keys(v).sort().map(k=>[k,v[k]])):v)
const requireThat=(condition,message)=>{if(!condition)throw Error(message)}
export async function writeCheckpoint(file,state,{write=writeFile,replace=rename,sleep=ms=>new Promise(r=>setTimeout(r,ms))}={}) {
  const temp=file+'.'+randomUUID()+'.tmp'
  await write(temp,JSON.stringify(state,null,2)+'\n',{flag:'wx'})
  // Windows readers/indexers can briefly deny replacement. Retry only this local atomic rename;
  // never retry an HTTP write or delete the old checkpoint as a workaround.
  for(let attempt=0;;attempt++) {
    try{await replace(temp,file);return}catch(e) {
      if(!['EPERM','EACCES','EBUSY'].includes(e.code) || attempt===7)throw e
      await sleep(Math.min(1000,50*2**attempt))
    }
  }
}
export async function loadPack(directory) {
  const root=resolve(directory),raw=await readFile(resolve(root,'pack.json')),catalog=JSON.parse(raw)
  requireThat(catalog.artifactVersion==='sandbox-demo-pack/v1' && catalog.entries?.length===6 && catalog.pairs?.length===5,'INVALID_PACK')
  const files={}
  for(const [name,hash] of Object.entries(catalog.files)) {
    const path=resolve(root,name);requireThat(path.startsWith(root+sep) && /^(scenarios|runs)\/[a-z0-9-]+\.json$/.test(name),'INVALID_PACK_PATH')
    const bytes=await readFile(path);requireThat(sha(bytes)===hash,`PACK_HASH_MISMATCH ${name}`);files[name]=JSON.parse(bytes)
  }
  for(const e of catalog.entries)requireThat(files[e.scenarioFile] && files[e.runFile] && files[e.runFile].runSpecKey===e.runSpecKey,'INVALID_PACK_ENTRY')
  return {catalog,files,digest:sha(raw)}
}
export function loopbackUrl(value) {
  const url=new URL(value)
  requireThat(['http:','https:'].includes(url.protocol) && ['localhost','127.0.0.1','[::1]'].includes(url.hostname)
    && !url.username && !url.password && !url.search && !url.hash,'LOOPBACK_URL_REQUIRED')
  return url.href.replace(/\/$/,'')
}
export async function request(base,path,body) {
  const response=await fetch(base+path,{method:body===undefined?'GET':'POST',headers:body===undefined?{}:{'Content-Type':'application/json','X-Sandbox-Request':'1'},
    body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(30000)})
  const value=await response.json()
  if(!response.ok){const failure=Error(`${response.status} ${value.errorCode||'REQUEST_FAILED'}`);failure.status=response.status;throw failure}
  return value
}
export async function publishDefinition(api,kind,definition) {
  const key=kind==='scenarios'?definition.scenarioKey:definition.runSpecKey
  let draft
  try{draft=await api(`/${kind}/${key}/draft-view`)}catch(e){if(e.status!==404)throw e}
  if(draft)requireThat(stable(draft.definition)===stable(definition),`EXISTING_DRAFT_DIFFERS ${key}`)
  else {
    const saved=await api(`/${kind}/guarded-draft`,{definition,expectedRowVersion:-1})
    draft={definition,rowVersion:saved.rowVersion}
  }
  const compiled=await api(`/${kind}/compile`,definition)
  const hash=kind==='scenarios'?compiled.scenarioDefinitionSha256:compiled.runSpecificationSha256
  requireThat(/^[a-f0-9]{64}$/.test(hash),'INVALID_COMPILE_RECEIPT')
  const revision=await api(`/${kind}/${key}/guarded-publish`,{expectedRowVersion:draft.rowVersion,expectedDefinitionSha256:hash})
  requireThat(Number.isInteger(revision.revision) && revision.revision>0 && revision.fingerprints?.[kind==='scenarios'?'scenarioDefinitionSha256':'runSpecificationSha256']===hash,'INVALID_PUBLISH_RECEIPT')
  return revision
}
export async function publishPack(pack,state,api,save) {
  const baseline=await api('/baseline');requireThat(baseline.baselineId===pack.catalog.baselineId,'BASELINE_MISMATCH')
  requireThat(!(await api('/workspace')).active_job_id,'WORKSPACE_BUSY')
  for(const entry of pack.catalog.entries) {
    if(!state.scenarios[entry.scenarioKey]) {
      const scene=await publishDefinition(api,'scenarios',pack.files[entry.scenarioFile])
      state.scenarios[entry.scenarioKey]=scene;await save()
    }
    if(!state.runs[entry.id]) {
      const run=structuredClone(pack.files[entry.runFile]),scene=state.scenarios[entry.scenarioKey]
      run.scenario={scenarioKey:scene.scenarioKey,revision:scene.revision,scenarioDefinitionSha256:scene.fingerprints.scenarioDefinitionSha256,
        effectiveScenarioDataSha256:scene.fingerprints.effectiveScenarioDataSha256}
      const published=await publishDefinition(api,'runs',run)
      state.runs[entry.id]={runSpecKey:published.runSpecKey,revision:published.revision,runSpecificationSha256:published.fingerprints.runSpecificationSha256}
      await save()
    }
  }
  if(state.phase!=='VERIFIED')state.phase='PUBLISHED';await save()
}
export async function executeEntry(entry,api,save,{sleep=ms=>new Promise(r=>setTimeout(r,ms)),pollMs=5000,onProgress=()=>{}}={}) {
  if(entry.status==='VERIFIED')return
  if(!entry.requestId){entry.requestId=randomUUID();await save()}
  if(!entry.jobId) {
    let receipt
    try{receipt=await api(`/start-requests/${entry.requestId}`)}catch(e){if(e.status!==404)throw e}
    receipt??=await api('/start-requests',{runSpecKey:entry.runSpecKey,revision:entry.revision,clientRequestId:entry.requestId})
    requireThat(receipt.clientRequestId===entry.requestId && receipt.runSpecKey===entry.runSpecKey && receipt.revision===entry.revision && typeof receipt.jobId==='string','INVALID_START_RECEIPT')
    entry.jobId=receipt.jobId;await save()
  }
  for(;;) {
    const job=await api(`/jobs/${entry.jobId}/view`)
    requireThat(job.jobId===entry.jobId && job.runSpecKey===entry.runSpecKey && job.revision===entry.revision,'JOB_IDENTITY_MISMATCH')
    entry.status=job.status;entry.executionId=job.executionId;entry.recordedLoops=job.progress?.recordedLoops;await save();onProgress(entry)
    requireThat(!job.attentionRequired && job.status!=='INTERRUPTED','JOB_INSPECTION_REQUIRED')
    if(job.status==='SUCCEEDED')break
    requireThat(!['FAILED','CANCELLED'].includes(job.status),`JOB_${job.status} ${job.failureCode||''}`)
    requireThat(['ACCEPTED','PREPARING','RUNNING','CANCEL_REQUESTED','FINALIZING'].includes(job.status),'UNKNOWN_JOB_STATUS')
    await sleep(pollMs)
  }
  requireThat(entry.executionId,'EXECUTION_ID_MISSING')
  const id=entry.executionId,summary=await api(`/executions/${id}/summary`),config=await api(`/executions/${id}/configuration`)
  requireThat(summary.executionId===id && summary.runSpecKey===entry.runSpecKey && summary.revision===entry.revision
    && summary.status==='COMPLETED' && summary.progress.requestedLoops===48 && summary.progress.recordedLoops===48 && summary.lastRecordedLoopIndex===47,'INCOMPLETE_EXECUTION')
  requireThat(config.executionId===id && config.runRevision.runSpecKey===entry.runSpecKey && config.runRevision.revision===entry.revision
    && config.runRevision.fingerprints.runSpecificationSha256===entry.runSpecificationSha256,'FROZEN_CONFIG_MISMATCH')
  const page=await api(`/executions/${id}/evaluations?offset=0&limit=100&fromLoopIndex=0&toLoopIndex=47`)
  requireThat(page.executionId===id && page.recordedLoops===48 && page.items.length===48 && page.hasMore===false
    && page.items.every((v,i)=>v.loopIndex===i && v.evaluation.loopIndex===i)
    && stable(page.items.at(-1).evaluation)===stable(summary.lastEvaluation),'HISTORY_FINAL_MISMATCH')
  entry.status='VERIFIED';entry.manifestSha256=summary.manifestSha256;entry.finalEvaluationSha256=page.items.at(-1).evaluationSha256
  entry.lastTickSha256=summary.lastTickSha256;entry.finalMetrics=summary.lastEvaluation.metrics;entry.configuration=config;await save()
}
async function originalHistories(api) {
  const result=[]
  for(let offset=0;;offset+=100) {
    const page=await api(`/executions?offset=${offset}&limit=100`)
    for(const item of page.items) {
      requireThat(['COMPLETED','FAILED','CANCELLED'].includes(item.execution_status),'EXISTING_ACTIVE_HISTORY_REQUIRES_REVIEW')
      const s=await api(`/executions/${item.execution_id}/summary`)
      result.push({id:s.executionId,manifest:s.manifestSha256,lastTick:s.lastTickSha256})
    }
    if(!page.hasMore)return result
  }
}
async function verifyOriginals(state,api) {
  for(const previous of state.originalHistories) {
    const s=await api(`/executions/${previous.id}/summary`)
    requireThat(s.manifestSha256===previous.manifest && s.lastTickSha256===previous.lastTick,'EXISTING_HISTORY_CHANGED')
  }
}
export async function runPack(pack,state,api,save,options={}) {
  requireThat(pack.catalog.entries.every(e=>state.runs[e.id]),'PUBLISH_ALL_CONFIGURATIONS_FIRST')
  if(!state.originalHistories){state.originalHistories=await originalHistories(api);await save()}
  for(const entry of pack.catalog.entries)await executeEntry(state.runs[entry.id],api,save,options)
  await verifyOriginals(state,api)
  state.comparisons=[]
  for(const pair of pack.catalog.pairs) {
    const left=state.runs[pair.left],right=state.runs[pair.right]
    const value=await api(`/comparisons?leftExecutionId=${left.executionId}&rightExecutionId=${right.executionId}`)
    requireThat(value.left.executionId===left.executionId && value.right.executionId===right.executionId
      && value.left.finalEvaluationSha256===left.finalEvaluationSha256 && value.right.finalEvaluationSha256===right.finalEvaluationSha256,'COMPARISON_IDENTITY_MISMATCH')
    state.comparisons.push({...pair,leftExecutionId:left.executionId,rightExecutionId:right.executionId,metrics:value.metrics,differences:value.differences})
  }
  state.phase='VERIFIED';await save()
}
export function displayManifest(pack,state,frontend) {
  requireThat(state.phase==='VERIFIED','COMPLETED_PACK_REQUIRED')
  return {artifactVersion:'sandbox-demo-results/v1',packId:pack.catalog.packId,baselineId:pack.catalog.baselineId,generatedAt:new Date().toISOString(),
    source:'REAL_SANDBOX_EXECUTIONS',matchingScope:pack.catalog.matchingScope,interpretation:pack.catalog.interpretation,fleets:pack.catalog.fleets,
    entries:pack.catalog.entries.map(e=>({id:e.id,title:e.title,scenarioKey:e.scenarioKey,...state.runs[e.id],configuration:undefined,requestId:undefined,jobId:undefined})),
    comparisons:state.comparisons.map(p=>({...p,url:`${frontend}/sandbox/comparison?left=${p.leftExecutionId}&right=${p.rightExecutionId}`}))}
}
export async function auditRuntime(pack,state,api) {
  requireThat(state.phase==='VERIFIED','COMPLETED_PACK_REQUIRED')
  const evidence=[]
  for(const item of pack.catalog.entries) {
    const entry=state.runs[item.id],tick=await api(`/executions/${entry.executionId}/ticks/47`)
    requireThat(tick.executionId===entry.executionId && tick.loopIndex===47,'RUNTIME_TICK_IDENTITY_MISMATCH')
    const database=tick.facts.database,vehicles=database.vehicle.map(v=>v.id).sort((a,b)=>a-b)
    const expected=pack.catalog.fleets[item.scenarioKey].vehicleIds.slice().sort((a,b)=>a-b)
    requireThat(stable(vehicles)===stable(expected),'RUNTIME_FLEET_MISMATCH')
    requireThat(database.weather_run.length===1,'RUNTIME_WEATHER_MISSING')
    const weather=database.weather_run[0],frozen=typeof weather.frozen_scenario_json==='string'?JSON.parse(weather.frozen_scenario_json):weather.frozen_scenario_json
    const events=typeof weather.frozen_event_configuration_json==='string'?JSON.parse(weather.frozen_event_configuration_json):weather.frozen_event_configuration_json
    const revision=entry.configuration.runRevision
    requireThat(stable(frozen.timeSlices)===stable(revision.weatherTimeline),'RUNTIME_WEATHER_TIMELINE_MISMATCH')
    requireThat(stable(events)===stable(revision.eventConfiguration),'RUNTIME_EVENT_CONFIGURATION_MISMATCH')
    const records=database.transport_random_event
    if(item.id==='f-events')requireThat(records.length>0,'NO_AUTO_EVENTS_OBSERVED_REVIEW_REQUIRED')
    else requireThat(records.length===0,'UNEXPECTED_AUTOMATIC_EVENTS')
    if(item.id==='c-rain')requireThat(frozen.timeSlices.every(s=>s.weatherType==='RAIN' && s.speedFactor===.8),'RUNTIME_RAIN_MISMATCH')
    evidence.push({id:item.id,executionId:entry.executionId,vehicles:vehicles.length,weatherSlices:frozen.timeSlices.length,
      allRain:frozen.timeSlices.every(s=>s.weatherType==='RAIN'),autoEnabled:events.autoEnabled,eventCount:records.length,
      eventTypes:[...new Set(records.map(r=>r.event_type))],eventSources:[...new Set(records.map(r=>r.trigger_source))],
      finalTickSha256:tick.tickSha256})
  }
  return {artifactVersion:'sandbox-demo-runtime-audit/v1',checkedAt:new Date().toISOString(),evidence}
}
export async function main(args=process.argv.slice(2)) {
  const [command,...rest]=args,options={}
  requireThat(['publish','run','report','audit'].includes(command),'Usage: node scripts/sandbox-demo.mjs publish|run|audit|report --pack=... --state=... [--display=...]')
  for(const arg of rest){const i=arg.indexOf('=');requireThat(arg.startsWith('--') && i>2,'Named arguments required');options[arg.slice(2,i)]=arg.slice(i+1)}
  requireThat(options.pack && options.state,'PACK_AND_STATE_REQUIRED')
  const apiBase=loopbackUrl(options.api||'http://localhost:8080/api/sandbox'),frontend=loopbackUrl(options.frontend||'http://localhost:5173')
  const pack=await loadPack(options.pack),file=resolve(options.state);await mkdir(dirname(file),{recursive:true})
  const lock=file+'.lock';let handle
  try {handle=await open(lock,'wx')}catch(e) {
    if(e.code!=='EEXIST')throw e
    const owner=JSON.parse(await readFile(lock,'utf8'));requireThat(Number.isInteger(owner.pid) && owner.pid>0,'INVALID_STATE_LOCK')
    let alive=true;try{process.kill(owner.pid,0)}catch(f){if(f.code==='ESRCH')alive=false;else throw f}
    requireThat(!alive,'STATE_IN_USE');await unlink(lock);handle=await open(lock,'wx')
  }
  try {
    await handle.writeFile(JSON.stringify({pid:process.pid}));let state
    try{state=JSON.parse(await readFile(file,'utf8'))}catch(e){if(e.code!=='ENOENT')throw e;state={artifactVersion:'sandbox-demo-state/v1',packDigest:pack.digest,apiBase,phase:'NEW',scenarios:{},runs:{}}}
    requireThat(state.artifactVersion==='sandbox-demo-state/v1' && state.packDigest===pack.digest && state.apiBase===apiBase,'STATE_PACK_OR_SERVER_MISMATCH')
    const save=()=>writeCheckpoint(file,state)
    const api=(path,body)=>request(apiBase,path,body)
    if(command==='publish')await publishPack(pack,state,api,save)
    if(command==='run')await runPack(pack,state,api,save,{onProgress:e=>process.stdout.write(`${e.runSpecKey} ${e.status} ${e.recordedLoops??'-'}/48\n`)})
    if(command==='audit') {
      state.runtimeAudit=await auditRuntime(pack,state,api);await save()
      process.stdout.write(JSON.stringify(state.runtimeAudit,null,2)+'\n')
    }
    if(command==='report') {
      requireThat(options.display,'DISPLAY_OUTPUT_REQUIRED')
      const report=displayManifest(pack,state,frontend);await writeFile(resolve(options.display),JSON.stringify(report,null,2)+'\n')
      for(const pair of report.comparisons)process.stdout.write(`${pair.title}: ${pair.url}\n`)
    }
    process.stdout.write(`DEMO_${state.phase}\n`)
  }finally {await handle.close();await unlink(lock)}
}
if(process.argv[1] && import.meta.url===pathToFileURL(resolve(process.argv[1])).href)main().catch(e=>{process.stderr.write(`DEMO_STOPPED ${e.message}\n`);process.exitCode=1})
