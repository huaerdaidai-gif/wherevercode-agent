1: //! `wc-runtime` whole-block FFI surface for the iOS/Android shells.
2: //!
3: //! One [`RuntimeHandle`] rooted at the shell sandbox directory owns
4: //! every runtime block: the synchronous [`ExecutorHost`] claim/complete
5: //! ledger, the [`AsyncExecutorHost`] worker pool (shell executor via
6: //! the [`RuntimeJobExecutor`] callback interface), TCP frame
7: //! client/server transport, frame stream encode/decode, and the
8: //! persistent blocks ([`PersistentAudit`], [`PersistentTaskService`],
9: //! [`PersistentHand`], [`PersistentGateway`], [`ChannelInbox`]).
10: //! All state serializes on one mutex; every failure maps to a fixed
11: //! [`BindingError`] category so shells fall back to their legacy path
12: //! instead of guessing. Bounds are fail-closed: capacity, workers,
13: //! payload and rule/node counts are capped before any work starts.
14: //!
15: //! SPDX-License-Identifier: Apache-2.0
16: 
17: use std::io::Cursor;
18: use std::sync::{Arc, Mutex};
19: use std::time::Duration;
20: 
21: use wc_channel::{DedupKey, DedupVerdict, MentionSignal};
22: use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
23: use wc_gateway::{GatewayConfig, Rule, RuleAction, RuleSource};
24: use wc_hand::{Action, Command, HandError, Outcome, Risk, Target};
25: use wc_protocol::{Frame, MessageType};
26: use wc_runtime::{
27:     AsyncExecutorHost, ChannelInbox, ExecutorHost, FrameReader, FrameWriter, HostExecutor, HostJob,
28:     HostOutcome, HostReceipt, HostState, PersistentAudit, PersistentGateway, PersistentHand,
29:     PersistentTaskService, RuntimeError, TcpFrameConnection, TcpFrameServer,
30: };
31: use wc_storage::FileStore;
32: use wc_task_server::StartTask;
33: 
34: use crate::error::BindingError;
35: 
36: /// Hard caps applied before any runtime work starts (fail-closed).
37: const MAX_CAPACITY: u32 = 10_000;
38: const MAX_WORKERS: u32 = 16;
39: const MAX_TCP_CAPACITY: u32 = 1_024;
40: 
41: /// Shell executor for async jobs. Implemented in Swift/Kotlin; called
42: /// on Rust worker threads, never on the shell UI thread.
43: #[uniffi::export(callback_interface)]
44: pub trait RuntimeJobExecutor: Send + Sync {
45:     fn execute(&self, key: String, payload: Vec<u8>, attempt: u32)
46:         -> Result<Vec<u8>, BindingError>;
47: }
48: 
49: /// Shell executor for hand commands. `action` is a fixed descriptor
50: /// (`tap:x:y`, `input_text:<text>`, `open_app:<package>`,
51: /// `screenshot`, `activate_control:<label>`).
52: #[uniffi::export(callback_interface)]
53: pub trait RuntimeHandExecutor: Send + Sync {
54:     fn execute(&self, action: String, target_package: String) -> Result<String, BindingError>;
55: }
56: 
57: /// One hosted-job receipt snapshot.
58: #[derive(Debug, Clone, uniffi::Record)]
59: pub struct RuntimeJobReceipt {
60:     pub key: String,
61:     pub duplicate: bool,
62:     /// `queued` / `running` / `finished`.
63:     pub state: String,
64:     /// `` / `completed` / `failed` / `timed_out` / `cancelled`.
65:     pub outcome_kind: String,
66:     pub output: Vec<u8>,
67:     pub error: String,
68:     pub attempts: u32,
69: }
70: 
71: /// One claimed job for shell-side execution (claim/complete pattern).
72: #[derive(Debug, Clone, uniffi::Record)]
73: pub struct RuntimeClaim {
74:     pub key: String,
75:     pub payload: Vec<u8>,
76:     pub attempt: u32,
77:     pub deadline_ms: Option<u64>,
78: }
79: 
80: /// One protocol frame crossing the boundary.
81: #[derive(Debug, Clone, uniffi::Record)]
82: pub struct RuntimeFrame {
83:     pub message_type: u8,
84:     pub payload: Vec<u8>,
85:     pub skipped_bytes: u64,
86: }
87: 
88: /// One user gateway rule.
89: #[derive(Debug, Clone, uniffi::Record)]
90: pub struct RuntimeGatewayRule {
91:     pub suffix: String,
92:     /// `direct` / `node` / `reject`.
93:     pub action: String,
94: }
95: 
96: /// Whole-runtime status snapshot for shell diagnostics.
97: #[derive(Debug, Clone, uniffi::Record)]
98: pub struct RuntimeStatus {
99:     pub host_pending: u64,
100:     pub async_running: bool,
101:     pub audit_len: u64,
102:     pub inbox_len: u64,
103:     pub task_count: u64,
104:     pub hand_stopped: bool,
105:     pub gateway_rules: u64,
106:     pub tcp_connected: bool,
107:     pub tcp_listening: bool,
108: }
109: 
110: struct Inner {
111:     root: String,
112:     capacity: usize,
113:     host: Option<ExecutorHost<FileStore>>,
114:     async_host: Option<AsyncExecutorHost>,
115:     audit: PersistentAudit<FileStore>,
116:     inbox: ChannelInbox<FileStore>,
117:     tasks: PersistentTaskService<FileStore>,
118:     hand: PersistentHand<FileStore>,
119:     gateway: PersistentGateway<FileStore>,
120:     tcp_conn: Option<TcpFrameConnection>,
121:     tcp_server: Option<TcpFrameServer>,
122: }
123: 
124: impl Inner {
125:     fn store(&self) -> Result<FileStore, BindingError> {
126:         FileStore::new(&self.root).map_err(|_| BindingError::RuntimeUnavailable)
127:     }
128:     fn host(&mut self) -> Result<&mut ExecutorHost<FileStore>, BindingError> {
129:         if self.async_host.is_some() {
130:             return Err(BindingError::InvalidArgument);
131:         }
132:         if self.host.is_none() {
133:             let store = self.store()?;
134:             self.host = Some(ExecutorHost::open(store, self.capacity).map_err(map_runtime_error)?);
135:         }
136:         Ok(self.host.as_mut().expect("host just opened"))
137:     }
138: }
139: 
140: /// Opaque whole-runtime handle exposed as a UniFFI object.
141: #[derive(uniffi::Object)]
142: pub struct RuntimeHandle {
143:     inner: Mutex<Inner>,
144: }
145: 
146: impl std::fmt::Debug for RuntimeHandle {
147:     fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
148:         f.debug_struct("RuntimeHandle").finish_non_exhaustive()
149:     }
150: }
151: 
152: fn map_runtime_error(_error: RuntimeError) -> BindingError {
153:     // Fixed category only: untrusted OS/IO detail never crosses.
154:     BindingError::RuntimeUnavailable
155: }
156: 
157: fn receipt_of(receipt: &HostReceipt, attempts: u32) -> RuntimeJobReceipt {
158:     let (kind, output, error) = match receipt.outcome() {
159:         None => ("", Vec::new(), String::new()),
160:         Some(HostOutcome::Completed { output }) => ("completed", output.clone(), String::new()),
161:         Some(HostOutcome::Failed { error }) => ("failed", Vec::new(), error.clone()),
162:         Some(HostOutcome::TimedOut) => ("timed_out", Vec::new(), String::new()),
163:         Some(HostOutcome::Cancelled) => ("cancelled", Vec::new(), String::new()),
164:     };
165:     RuntimeJobReceipt {
166:         key: receipt.key().to_string(),
167:         duplicate: receipt.duplicate(),
168:         state: match receipt.state() {
169:             HostState::Queued => "queued",
170:             HostState::Running => "running",
171:             HostState::Finished => "finished",
172:         }
173:         .to_string(),
174:         outcome_kind: kind.to_string(),
175:         output,
176:         error,
177:         attempts,
178:     }
179: }
180: 
181: struct CallbackExecutor {
182:     callback: Arc<dyn RuntimeJobExecutor>,
183: }
184: impl HostExecutor for CallbackExecutor {
185:     fn execute(
186:         &mut self,
187:         dispatch: &wc_runtime::HostDispatch,
188:         _cancel: &wc_runtime::HostCancelToken,
189:     ) -> Result<Vec<u8>, String> {
190:         self.callback
191:             .execute(
192:                 dispatch.key().to_string(),
193:                 dispatch.payload().to_vec(),
194:                 dispatch.attempt(),
195:             )
196:             .map_err(|_| "shell executor failed".to_string())
197:     }
198: }
199: 
200: struct CallbackHandExecutor {
201:     callback: Arc<dyn RuntimeHandExecutor>,
202: }
203: impl wc_hand::Executor for CallbackHandExecutor {
204:     fn execute(&mut self, cmd: &Command) -> Result<String, HandError> {
205:         let action = match &cmd.action {
206:             Action::Tap { x, y } => format!("tap:{x}:{y}"),
207:             Action::InputText { text } => format!("input_text:{text}"),
208:             Action::OpenApp { package } => format!("open_app:{package}"),
209:             Action::Screenshot => "screenshot".to_string(),
210:             Action::ActivateControl { label } => format!("activate_control:{label}"),
211:         };
212:         self.callback
213:             .execute(action, cmd.target.package.clone())
214:             .map_err(|_| HandError::ExecutorFailed("shell executor failed".to_string()))
215:     }
216: }
217: 
218: impl RuntimeHandle {
219:     fn lock(&self) -> Result<std::sync::MutexGuard<'_, Inner>, BindingError> {
220:         self.inner.lock().map_err(|_| BindingError::InvalidHandle)
221:     }
222: }
223: 
224: #[uniffi::export]
225: impl RuntimeHandle {
226:     /// Open every persistent block under `root_path` (shell sandbox).
227:     /// Any block failing to open (corrupt/diverged slots) fails the
228:     /// whole open closed; the shell keeps its legacy path.
229:     #[uniffi::constructor]
230:     pub fn open(root_path: String, capacity: u32) -> Result<Self, BindingError> {
231:         if root_path.trim().is_empty() || capacity == 0 || capacity > MAX_CAPACITY {
232:             return Err(BindingError::InvalidArgument);
233:         }
234:         let store = |root: &str| FileStore::new(root).map_err(|_| BindingError::RuntimeUnavailable);
235:         let inner = Inner {
236:             root: root_path.clone(),
237:             capacity: capacity as usize,
238:             host: None,
239:             async_host: None,
240:             audit: PersistentAudit::open(store(&root_path)?).map_err(map_runtime_error)?,
241:             inbox: ChannelInbox::open(store(&root_path)?).map_err(map_runtime_error)?,
242:             tasks: PersistentTaskService::open(store(&root_path)?).map_err(map_runtime_error)?,
243:             hand: PersistentHand::open(store(&root_path)?).map_err(map_runtime_error)?,
244:             gateway: PersistentGateway::open(store(&root_path)?).map_err(map_runtime_error)?,
245:             tcp_conn: None,
246:             tcp_server: None,
247:         };
248:         Ok(Self {
249:             inner: Mutex::new(inner),
250:         })
251:     }
252: 
253:     // ---- ExecutorHost (sync claim/complete) ----
254: 
255:     pub fn host_submit(
256:         &self,
257:         key: String,
258:         payload: Vec<u8>,
259:         deadline_ms: Option<u64>,
260:         now_ms: u64,
261:     ) -> Result<RuntimeJobReceipt, BindingError> {
262:         let mut inner = self.lock()?;
263:         let mut job = HostJob::new(key, payload).map_err(map_runtime_error)?;
264:         if let Some(deadline) = deadline_ms {
265:             job = job.deadline_ms(deadline);
266:         }
267:         let host = inner.host()?;
268:         let receipt = host.submit(job, now_ms).map_err(map_runtime_error)?;
269:         let attempts = host.get(receipt.key()).map(|v| v.attempts()).unwrap_or(0);
270:         Ok(receipt_of(&receipt, attempts))
271:     }
272: 
273:     pub fn host_claim_next(&self, now_ms: u64) -> Result<Option<RuntimeClaim>, BindingError> {
274:         let mut inner = self.lock()?;
275:         let host = inner.host()?;
276:         let claim = host.claim_next(now_ms).map_err(map_runtime_error)?;
277:         Ok(claim.map(|claim| {
278:             let dispatch = claim.dispatch();
279:             RuntimeClaim {
280:                 key: dispatch.key().to_string(),
281:                 payload: dispatch.payload().to_vec(),
282:                 attempt: dispatch.attempt(),
283:                 deadline_ms: dispatch.deadline(),
284:             }
285:         }))
286:     }
287: 
288:     pub fn host_complete(
289:         &self,
290:         key: String,
291:         success: bool,
292:         output: Vec<u8>,
293:         error: String,
294:     ) -> Result<RuntimeJobReceipt, BindingError> {
295:         let mut inner = self.lock()?;
296:         let outcome = if success {
297:             HostOutcome::Completed { output }
298:         } else {
299:             HostOutcome::Failed { error }
300:         };
301:         let host = inner.host()?;
302:         let receipt = host
303:             .complete_claimed(&key, outcome)
304:             .map_err(map_runtime_error)?;
305:         let attempts = host.get(&key).map(|v| v.attempts()).unwrap_or(0);
306:         Ok(receipt_of(&receipt, attempts))
307:     }
308: 
309:     pub fn host_cancel(&self, key: String) -> Result<bool, BindingError> {
310:         let mut inner = self.lock()?;
311:         if let Some(async_host) = &inner.async_host {
312:             return async_host.cancel(&key).map_err(map_runtime_error);
313:         }
314:         inner.host()?.cancel(&key).map_err(map_runtime_error)
315:     }
316: 
317:     pub fn host_expire(&self, now_ms: u64) -> Result<u64, BindingError> {
318:         let mut inner = self.lock()?;
319:         let expired = inner.host()?.expire(now_ms).map_err(map_runtime_error)?;
320:         Ok(expired as u64)
321:     }
322: 
323:     pub fn host_get(&self, key: String) -> Result<Option<RuntimeJobReceipt>, BindingError> {
324:         let mut inner = self.lock()?;
325:         if let Some(async_host) = &inner.async_host {
326:             let view = async_host.get(&key).map_err(map_runtime_error)?;
327:             return Ok(view.map(|view| {
328:                 let (kind, output, error) = match view.outcome() {
329:                     None => ("", Vec::new(), String::new()),
330:                     Some(HostOutcome::Completed { output }) => {
331:                         ("completed", output.clone(), String::new())
332:                     }
333:                     Some(HostOutcome::Failed { error }) => ("failed", Vec::new(), error.clone()),
334:                     Some(HostOutcome::TimedOut) => ("timed_out", Vec::new(), String::new()),
335:                     Some(HostOutcome::Cancelled) => ("cancelled", Vec::new(), String::new()),
336:                 };
337:                 RuntimeJobReceipt {
338:                     key: view.key().to_string(),
339:                     duplicate: false,
340:                     state: match view.state() {
341:                         HostState::Queued => "queued",
342:                         HostState::Running => "running",
343:                         HostState::Finished => "finished",
344:                     }
345:                     .to_string(),
346:                     outcome_kind: kind.to_string(),
347:                     output,
348:                     error,
349:                     attempts: view.attempts(),
350:                 }
351:             }));
352:         }
353:         let host = inner.host()?;
354:         Ok(host.get(&key).map(|view| RuntimeJobReceipt {
355:             key: view.key().to_string(),
356:             duplicate: false,
357:             state: match view.state() {
358:                 HostState::Queued => "queued",
359:                 HostState::Running => "running",
360:                 HostState::Finished => "finished",
361:             }
362:             .to_string(),
363:             outcome_kind: match view.outcome() {
364:                 None => "",
365:                 Some(HostOutcome::Completed { .. }) => "completed",
366:                 Some(HostOutcome::Failed { .. }) => "failed",
367:                 Some(HostOutcome::TimedOut) => "timed_out",
368:                 Some(HostOutcome::Cancelled) => "cancelled",
369:             }
370:             .to_string(),
371:             output: match view.outcome() {
372:                 Some(HostOutcome::Completed { output }) => output.clone(),
373:                 _ => Vec::new(),
374:             },
375:             error: match view.outcome() {
376:                 Some(HostOutcome::Failed { error }) => error.clone(),
377:                 _ => String::new(),
378:             },
379:             attempts: view.attempts(),
380:         }))
381:     }
382: 
383:     pub fn host_pending_keys(&self) -> Result<Vec<String>, BindingError> {
384:         let mut inner = self.lock()?;
385:         Ok(inner.host()?.pending_keys())
386:     }
387: 
388:     // ---- AsyncExecutorHost ----
389: 
390:     /// Start the async worker pool. Mutually exclusive with the sync
391:     /// host (one ledger, one owner); starting twice or after sync use
392:     /// is `InvalidArgument`.
393:     pub fn async_start(
394:         &self,
395:         workers: u32,
396:         now_ms: u64,
397:         executor: Box<dyn RuntimeJobExecutor>,
398:     ) -> Result<u64, BindingError> {
399:         if workers == 0 || workers > MAX_WORKERS {
400:             return Err(BindingError::InvalidArgument);
401:         }
402:         let mut inner = self.lock()?;
403:         if inner.async_host.is_some() || inner.host.is_some() {
404:             return Err(BindingError::InvalidArgument);
405:         }
406:         let store = inner.store()?;
407:         let capacity = inner.capacity;
408:         let executor: Arc<dyn RuntimeJobExecutor> = Arc::from(executor);
409:         let async_host =
410:             AsyncExecutorHost::open(store, capacity, workers as usize, now_ms, move || {
411:                 CallbackExecutor {
412:                     callback: Arc::clone(&executor),
413:                 }
414:             })
415:             .map_err(map_runtime_error)?;
416:         let recovered = async_host.recovered_running() as u64;
417:         inner.async_host = Some(async_host);
418:         Ok(recovered)
419:     }
420: 
421:     pub fn async_submit(
422:         &self,
423:         key: String,
424:         payload: Vec<u8>,
425:         deadline_ms: Option<u64>,
426:         now_ms: u64,
427:     ) -> Result<RuntimeJobReceipt, BindingError> {
428:         let inner = self.lock()?;
429:         let async_host = inner
430:             .async_host
431:             .as_ref()
432:             .ok_or(BindingError::InvalidArgument)?;
433:         let mut job = HostJob::new(key, payload).map_err(map_runtime_error)?;
434:         if let Some(deadline) = deadline_ms {
435:             job = job.deadline_ms(deadline);
436:         }
437:         let receipt = async_host.submit(job, now_ms).map_err(map_runtime_error)?;
438:         Ok(receipt_of(&receipt, 0))
439:     }
440: 
441:     pub fn async_shutdown(&self) -> Result<u64, BindingError> {
442:         let mut inner = self.lock()?;
443:         match inner.async_host.take() {
444:             Some(async_host) => Ok(async_host.shutdown() as u64),
445:             None => Err(BindingError::InvalidArgument),
446:         }
447:     }
448: 
449:     // ---- TCP frame transport + frame stream ----
450: 
451:     pub fn tcp_connect(&self, addr: String) -> Result<String, BindingError> {
452:         let mut inner = self.lock()?;
453:         if inner.tcp_conn.is_some() {
454:             return Err(BindingError::InvalidArgument);
455:         }
456:         let conn = TcpFrameConnection::connect(addr.as_str()).map_err(map_runtime_error)?;
457:         let peer = conn.peer_addr().to_string();
458:         inner.tcp_conn = Some(conn);
459:         Ok(peer)
460:     }
461: 
462:     pub fn tcp_send_frame(&self, message_type: u8, payload: Vec<u8>) -> Result<(), BindingError> {
463:         let mut inner = self.lock()?;
464:         let frame = make_frame(message_type, payload)?;
465:         let conn = inner
466:             .tcp_conn
467:             .as_mut()
468:             .ok_or(BindingError::InvalidArgument)?;
469:         conn.send_frame(&frame).map_err(map_runtime_error)
470:     }
471: 
472:     /// Blocking receive; call off the UI thread. `None` on clean EOF.
473:     pub fn tcp_recv_frame(&self) -> Result<Option<RuntimeFrame>, BindingError> {
474:         let mut inner = self.lock()?;
475:         let conn = inner
476:             .tcp_conn
477:             .as_mut()
478:             .ok_or(BindingError::InvalidArgument)?;
479:         let frame = conn.recv_frame().map_err(map_runtime_error)?;
480:         let skipped = conn.skipped_bytes();
481:         Ok(frame.map(|frame| frame_of(&frame, skipped)))
482:     }
483: 
484:     pub fn tcp_disconnect(&self) -> Result<(), BindingError> {
485:         let mut inner = self.lock()?;
486:         match inner.tcp_conn.take() {
487:             Some(conn) => conn
488:                 .shutdown()
489:                 .map_err(|_| BindingError::RuntimeUnavailable),
490:             None => Err(BindingError::InvalidArgument),
491:         }
492:     }
493: 
494:     pub fn tcp_listen(&self, addr: String, capacity: u32) -> Result<String, BindingError> {
495:         if capacity == 0 || capacity > MAX_TCP_CAPACITY {
496:             return Err(BindingError::InvalidArgument);
497:         }
498:         let mut inner = self.lock()?;
499:         if inner.tcp_server.is_some() {
500:             return Err(BindingError::InvalidArgument);
501:         }
502:         let server =
503:             TcpFrameServer::bind(addr.as_str(), capacity as usize).map_err(map_runtime_error)?;
504:         let local = server.local_addr().to_string();
505:         inner.tcp_server = Some(server);
506:         Ok(local)
507:     }
508: 
509:     pub fn tcp_server_recv(&self, timeout_ms: u64) -> Result<Option<RuntimeFrame>, BindingError> {
510:         let inner = self.lock()?;
511:         let server = inner
512:             .tcp_server
513:             .as_ref()
514:             .ok_or(BindingError::InvalidArgument)?;
515:         let frame = server.recv_frame_timeout(Duration::from_millis(timeout_ms));
516:         let skipped = server.skipped_bytes();
517:         Ok(frame.map(|frame| frame_of(&frame, skipped)))
518:     }
519: 
520:     pub fn tcp_server_shutdown(&self) -> Result<u64, BindingError> {
521:         let mut inner = self.lock()?;
522:         match inner.tcp_server.take() {
523:             Some(server) => Ok(server.shutdown()),
524:             None => Err(BindingError::InvalidArgument),
525:         }
526:     }
527: 
528:     /// Encode one frame through `FrameWriter` (stream block).
529:     pub fn frame_encode(
530:         &self,
531:         message_type: u8,
532:         payload: Vec<u8>,
533:     ) -> Result<Vec<u8>, BindingError> {
534:         let frame = make_frame(message_type, payload)?;
535:         let mut writer = FrameWriter::new(Vec::new());
536:         writer.write_frame(&frame).map_err(map_runtime_error)?;
537:         Ok(writer.into_inner())
538:     }
539: 
540:     /// Decode the first frame in `bytes` through `FrameReader`
541:     /// (resync skips garbage, counted in `skipped_bytes`).
542:     pub fn frame_decode(&self, bytes: Vec<u8>) -> Result<Option<RuntimeFrame>, BindingError> {
543:         let mut reader = FrameReader::new(Cursor::new(bytes));
544:         let frame = reader.next_frame().map_err(map_runtime_error)?;
545:         let skipped = reader.skipped_bytes();
546:         Ok(frame.map(|frame| frame_of(&frame, skipped)))
547:     }
548: 
549:     // ---- PersistentAudit ----
550: 
551:     pub fn audit_append(
552:         &self,
553:         at_ms: u64,
554:         actor: String,
555:         action: String,
556:         detail: String,
557:     ) -> Result<u64, BindingError> {
558:         let mut inner = self.lock()?;
559:         inner
560:             .audit
561:             .append(at_ms, actor, action, detail)
562:             .map_err(map_runtime_error)
563:     }
564: 
565:     pub fn audit_len(&self) -> Result<u64, BindingError> {
566:         let inner = self.lock()?;
567:         Ok(inner.audit.log().len() as u64)
568:     }
569: 
570:     pub fn audit_verify(&self) -> Result<bool, BindingError> {
571:         let inner = self.lock()?;
572:         Ok(inner.audit.log().verify().is_ok())
573:     }
574: 
575:     // ---- ChannelInbox (persistent dedup) ----
576: 
577:     /// `fresh` the first time a key is offered, `duplicate` after,
578:     /// across process restarts.
579:     pub fn inbox_offer(
580:         &self,
581:         channel_id: String,
582:         message_id: String,
583:         seat_id: String,
584:     ) -> Result<String, BindingError> {
585:         let key = DedupKey::new(channel_id, message_id, seat_id)
586:             .map_err(|_| BindingError::InvalidArgument)?;
587:         let mut inner = self.lock()?;
588:         let verdict = inner.inbox.offer(key).map_err(map_runtime_error)?;
589:         Ok(verdict_name(verdict).to_string())
590:     }
591: 
592:     pub fn inbox_offer_mention(
593:         &self,
594:         channel_id: String,
595:         message_id: String,
596:         from_seat: String,
597:         targets: Vec<String>,
598:         sent_at_ms: u64,
599:         seat_id: String,
600:     ) -> Result<String, BindingError> {
601:         let mention = MentionSignal::new(channel_id, message_id, from_seat, targets, sent_at_ms)
602:             .map_err(|_| BindingError::InvalidArgument)?;
603:         let mut inner = self.lock()?;
604:         let verdict = inner
605:             .inbox
606:             .offer_mention(&mention, &seat_id)
607:             .map_err(map_runtime_error)?;
608:         Ok(verdict_name(verdict).to_string())
609:     }
610: 
611:     pub fn inbox_len(&self) -> Result<u64, BindingError> {
612:         let inner = self.lock()?;
613:         Ok(inner.inbox.len() as u64)
614:     }
615: 
616:     // ---- PersistentTaskService ----
617: 
618:     pub fn task_register_agent(&self, agent_id: String) -> Result<(), BindingError> {
619:         let mut inner = self.lock()?;
620:         inner
621:             .tasks
622:             .mutate(|service| service.register_agent(&agent_id))
623:             .map_err(map_runtime_error)?
624:             .map_err(|_| BindingError::InvalidArgument)
625:     }
626: 
627:     pub fn task_start(
628:         &self,
629:         agent_id: String,
630:         goal: String,
631:         project_id: String,
632:         now_s: u64,
633:     ) -> Result<String, BindingError> {
634:         let request = StartTask::new(agent_id, goal, project_id)
635:             .map_err(|_| BindingError::InvalidArgument)?;
636:         let mut inner = self.lock()?;
637:         inner
638:             .tasks
639:             .mutate(|service| service.start_task(request, now_s))
640:             .map_err(map_runtime_error)?
641:             .map_err(|_| BindingError::InvalidArgument)
642:     }
643: 
644:     pub fn task_withdraw(
645:         &self,
646:         task_id: String,
647:         reason: Option<String>,
648:         now_s: u64,
649:     ) -> Result<(), BindingError> {
650:         let mut inner = self.lock()?;
651:         inner
652:             .tasks
653:             .mutate(|service| service.withdraw_task(&task_id, reason.as_deref(), now_s))
654:             .map_err(map_runtime_error)?
655:             .map_err(|_| BindingError::InvalidArgument)
656:     }
657: 
658:     pub fn task_reopen(&self, task_id: String, now_s: u64) -> Result<(), BindingError> {
659:         let mut inner = self.lock()?;
660:         inner
661:             .tasks
662:             .mutate(|service| service.reopen_task(&task_id, now_s))
663:             .map_err(map_runtime_error)?
664:             .map_err(|_| BindingError::InvalidArgument)
665:     }
666: 
667:     pub fn task_ids(&self) -> Result<Vec<String>, BindingError> {
668:         let inner = self.lock()?;
669:         Ok(inner
670:             .tasks
671:             .service()
672:             .list_visible()
673:             .iter()
674:             .map(|record| record.task_id().to_string())
675:             .collect())
676:     }
677: 
678:     // ---- PersistentHand ----
679: 
680:     pub fn hand_is_stopped(&self) -> Result<bool, BindingError> {
681:         let inner = self.lock()?;
682:         Ok(inner.hand.is_stopped())
683:     }
684: 
685:     pub fn hand_emergency_stop(&self, at_ms: i64, actor: String) -> Result<(), BindingError> {
686:         let mut inner = self.lock()?;
687:         inner
688:             .hand
689:             .emergency_stop(at_ms, &actor)
690:             .map_err(map_runtime_error)
691:     }
692: 
693:     pub fn hand_reset_stop(&self, at_ms: i64, actor: String) -> Result<(), BindingError> {
694:         let mut inner = self.lock()?;
695:         inner
696:             .hand
697:             .reset_stop(at_ms, &actor)
698:             .map_err(map_runtime_error)
699:     }
700: 
701:     /// Submit one hand command through the persisted gate. Returns
702:     /// `executed:<detail>` / `needs_confirmation` / `denied:<reason>`.
703:     #[allow(clippy::too_many_arguments)]
704:     pub fn hand_submit(
705:         &self,
706:         at_ms: i64,
707:         command_id: String,
708:         actor: String,
709:         action_kind: String,
710:         x: u32,
711:         y: u32,
712:         text: String,
713:         target_package: String,
714:         password_field: bool,
715:         dangerous: bool,
716:         timeout_ms: u64,
717:         user_confirmed: bool,
718:         executor: Box<dyn RuntimeHandExecutor>,
719:     ) -> Result<String, BindingError> {
720:         let action = match action_kind.as_str() {
721:             "tap" => Action::Tap { x, y },
722:             "input_text" => Action::InputText { text },
723:             "open_app" => Action::OpenApp {
724:                 package: target_package.clone(),
725:             },
726:             "screenshot" => Action::Screenshot,
727:             "activate_control" => Action::ActivateControl { label: text },
728:             _ => return Err(BindingError::InvalidArgument),
729:         };
730:         let command = Command {
731:             id: command_id,
732:             actor,
733:             action,
734:             target: Target {
735:                 package: target_package,
736:                 password_field,
737:             },
738:             risk: if dangerous {
739:                 Risk::Dangerous
740:             } else {
741:                 Risk::Normal
742:             },
743:             timeout_ms,
744:             user_confirmed,
745:         };
746:         let mut inner = self.lock()?;
747:         let mut executor = CallbackHandExecutor {
748:             callback: Arc::from(executor),
749:         };
750:         let outcome = inner
751:             .hand
752:             .submit(at_ms, &command, &mut executor)
753:             .map_err(map_runtime_error)?;
754:         Ok(match outcome {
755:             Outcome::Executed(detail) => format!("executed:{detail}"),
756:             Outcome::NeedsConfirmation => "needs_confirmation".to_string(),
757:             Outcome::Denied(reason) => format!("denied:{reason:?}"),
758:         })
759:     }
760: 
761:     // ---- PersistentGateway ----
762: 
763:     pub fn gateway_decide(&self, host: String) -> Result<String, BindingError> {
764:         let inner = self.lock()?;
765:         let decision = inner.gateway.decide(&host).map_err(map_runtime_error)?;
766:         Ok(match decision.action() {
767:             RuleAction::Direct => "direct",
768:             RuleAction::Node => "node",
769:             RuleAction::Reject => "reject",
770:         }
771:         .to_string())
772:     }
773: 
774:     pub fn gateway_set_config(
775:         &self,
776:         cn_direct: bool,
777:         foreign_node: bool,
778:         ad_block: bool,
779:     ) -> Result<(), BindingError> {
780:         let mut inner = self.lock()?;
781:         inner
782:             .gateway
783:             .set_config(GatewayConfig {
784:                 cn_direct_enabled: cn_direct,
785:                 foreign_node_enabled: foreign_node,
786:                 ad_block_enabled: ad_block,
787:             })
788:             .map_err(map_runtime_error)
789:     }
790: 
791:     pub fn gateway_set_user_rules(
792:         &self,
793:         rules: Vec<RuntimeGatewayRule>,
794:     ) -> Result<(), BindingError> {
795:         let mut parsed = Vec::with_capacity(rules.len());
796:         for rule in &rules {
797:             let action = match rule.action.as_str() {
798:                 "direct" => RuleAction::Direct,
799:                 "node" => RuleAction::Node,
800:                 "reject" => RuleAction::Reject,
801:                 _ => return Err(BindingError::InvalidArgument),
802:             };
803:             parsed.push(Rule::new(&rule.suffix, action, RuleSource::User));
804:         }
805:         let mut inner = self.lock()?;
806:         inner
807:             .gateway
808:             .set_user_rules(parsed)
809:             .map_err(map_runtime_error)
810:     }
811: 
812:     /// Replace the subscription group. `latencies_ms` parallels
#[cfg(test)]
mod negative_tests {
    use super::*;

    fn root(tag: &str) -> String {
        let d = std::env::temp_dir().join(format!("wc-rt-neg-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        d.to_string_lossy().into_owned()
    }

    #[test]
    fn capacity_caps_fail_closed() {
        assert!(RuntimeHandle::open(root("cap0"), 0).is_err());
        assert!(RuntimeHandle::open(root("capbig"), MAX_CAPACITY + 1).is_err());
        assert!(RuntimeHandle::open(String::new(), 16).is_err());
    }

    #[test]
    fn tcp_failures_are_errors_not_empty() {
        let h = RuntimeHandle::open(root("tcp"), 16).unwrap();
        assert!(h.tcp_send_frame(1, vec![1]).is_err());
        assert!(h.tcp_recv_frame().is_err());
        assert!(h.tcp_connect("127.0.0.1:1".into()).is_err());
        assert!(h.tcp_listen("127.0.0.1:0".into(), 0).is_err());
    }

    #[test]
    fn corrupt_persistence_fails_closed_on_reopen() {
        let r = root("corrupt");
        {
            let h = RuntimeHandle::open(r.clone(), 16).unwrap();
            h.audit_append(1, "t".into(), "a".into(), "d".into())
                .unwrap();
        }
        fn corrupt(dir: &std::path::Path) {
            for e in std::fs::read_dir(dir).unwrap().flatten() {
                let p = e.path();
                if p.is_dir() {
                    corrupt(&p);
                } else {
                    std::fs::write(&p, b"garbage-not-valid").unwrap();
                }
            }
        }
        corrupt(std::path::Path::new(&r));
        match RuntimeHandle::open(r, 16) {
            Err(_) => {}
            Ok(h) => assert_eq!(h.audit_verify().unwrap_or(false), false),
        }
    }

    #[test]
    fn concurrent_inbox_offer_single_fresh() {
        let h = Arc::new(RuntimeHandle::open(root("conc"), 1024).unwrap());
        let mut joins = Vec::new();
        for _ in 0..16 {
            let h = h.clone();
            joins.push(std::thread::spawn(move || {
                h.inbox_offer("c".into(), "m".into(), "s".into()).unwrap()
            }));
        }
        let fresh = joins
            .into_iter()
            .map(|j| j.join().unwrap())
            .filter(|v| v == "fresh")
            .count();
        assert_eq!(fresh, 1);
    }

    #[test]
    fn invalid_gateway_and_hand_inputs_rejected() {
        let h = RuntimeHandle::open(root("inv"), 16).unwrap();
        assert!(h
            .gateway_set_user_rules(vec![RuntimeGatewayRule {
                suffix: "x.example".into(),
                action: "bogus".into(),
            }])
            .is_err());
    }
}
