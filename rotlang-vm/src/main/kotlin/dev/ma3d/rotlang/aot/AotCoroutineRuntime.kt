package dev.ma3d.rotlang.aot

/**
 * The Rust coroutine scheduler emitted into AOT files whose program uses
 * suspend functions/lambdas or the coroutine intrinsics. It is a faithful
 * port of the VM's deterministic scheduler (`CoroutineScheduler` in
 * Coroutines.kt): same structured concurrency, same cancellation
 * delivery at suspension points, same channel semantics, same typed
 * result/error maps, same (wake tick, launch order) ready ordering, so
 * a replay produces identical interleavings on the VM and natively.
 *
 * Suspend bodies compile to explicit state machines (see
 * [AotSuspendCodegen]): each activation is a [RotFrame] in the task's
 * frame stack, locals in shared cells, try/catch as a handler stack.
 * The scheduler owns tasks/channels in a `thread_local!`, matching the
 * globals model; the host advances time explicitly
 * (`ma3d_rot_advance`, one call per game tick) and there is no wall
 * clock anywhere. Generated binaries drain the scheduler after `main`
 * so `launch` from the initializer behaves like the VM test harness
 * (`runUntilIdle`); library exports leave time to the host.
 */
internal object AotCoroutineRuntime {
    /** Complete scheduler source, appended after the base runtime. */
    public val source: String =
        """
        // ---- Coroutine scheduler (structured concurrency, tick-driven) ----
        // Port of the VM scheduler: launch/async/supervisorLaunch,
        // coroutineScope/withTimeout, delayTicks/yieldNow, await/
        // awaitResult/joinAll, channels, cancellation at suspension
        // points. Deterministic: ready tasks run in (wake tick, launch
        // order); time only moves through rot_sched_advance.

        use std::collections::VecDeque;

        #[derive(Clone, Copy, PartialEq, Eq)]
        pub enum RotTaskState {
            Ready,
            Running,
            Waiting,
            WaitingChildren,
            Completed,
            Failed,
            Cancelled,
        }

        impl RotTaskState {
            pub fn is_finished(self) -> bool {
                matches!(
                    self,
                    RotTaskState::Completed | RotTaskState::Failed | RotTaskState::Cancelled
                )
            }

            pub fn script_name(self) -> &'static str {
                match self {
                    RotTaskState::Ready => "ready",
                    RotTaskState::Running => "running",
                    RotTaskState::Waiting => "waiting",
                    RotTaskState::WaitingChildren => "waiting_children",
                    RotTaskState::Completed => "completed",
                    RotTaskState::Failed => "failed",
                    RotTaskState::Cancelled => "cancelled",
                }
            }
        }

        #[derive(Clone, Copy, PartialEq, Eq)]
        pub enum RotTaskKind {
            Root,
            Launch,
            Async,
            Supervisor,
        }

        pub enum RotWait {
            UntilTick(i64),
            AwaitTask {
                task: i64,
                as_result: bool,
                deadline: Option<i64>,
            },
            JoinAll(Vec<i64>),
            ChannelSend {
                channel: i64,
                value: Value,
            },
            ChannelReceive {
                channel: i64,
            },
            Children,
        }

        pub struct RotTask {
            pub id: i64,
            pub parent: i64,
            pub kind: RotTaskKind,
            pub name: String,
            pub state: RotTaskState,
            pub wait: Option<RotWait>,
            pub wake_tick: i64,
            pub sequence: i64,
            pub started: bool,
            pub result: Option<Result<Value, Thrown>>,
            pub pending: Option<Result<Value, Thrown>>,
            pub cancel_requested: bool,
            pub cancel_reason: String,
            pub children: Vec<i64>,
            pub resume: Option<Result<Value, Thrown>>,
            pub stack: Vec<(RotStepFn, RotFrame)>,
            pub entry: Option<Value>,
        }

        pub struct RotChannel {
            pub capacity: usize,
            pub buffer: VecDeque<Value>,
            pub send_waiters: VecDeque<i64>,
            pub receive_waiters: VecDeque<i64>,
            pub closed: bool,
        }

        pub struct RotScheduler {
            pub tasks: Vec<RotTask>,
            pub channels: Vec<RotChannel>,
            pub tick: i64,
            pub next_sequence: i64,
            pub running: i64,
            pub steps: i64,
            pub budget_exceeded: bool,
            pub max_steps: i64,
        }

        thread_local! {
            // The scheduler is re-entered while a task slice runs: script
            // intrinsics (launch, channel, cancelTask, ...) call back
            // into it from inside advance(). Access is strictly
            // sequential on one thread and the running task's frame
            // stack is taken out before its slice runs, so no task or
            // channel record is aliased; the UnsafeCell only models
            // that re-entrancy, which RefCell would reject.
            static ROT_SCHED: std::cell::UnsafeCell<Option<Box<RotScheduler>>> =
                std::cell::UnsafeCell::new(None);
            static ROT_CURRENT_TASK: std::cell::Cell<i64> = std::cell::Cell::new(0);
        }

        pub fn rot_sched_current() -> i64 {
            ROT_CURRENT_TASK.with(|cell| cell.get())
        }

        pub fn rot_sched_tick() -> i64 {
            rot_sched_with(|sched| sched.tick)
        }

        pub fn rot_sched_active() -> i64 {
            rot_sched_with(|sched| sched.active_count())
        }

        /// Clears every task and channel (initializer re-run parity).
        pub fn rot_sched_reset() {
            rot_sched_with(|sched| *sched = RotScheduler::new());
            ROT_CURRENT_TASK.with(|cell| cell.set(0));
        }

        /// Int operand of a coroutine intrinsic, VM-parity type error.
        pub fn rot_sched_int(value: &Value, what: &str) -> Result<i64, Thrown> {
            match value {
                Value::Int(number) => Ok(*number),
                other => Err(rot_type_error(format!(
                    "{} expects Int, got {}",
                    what,
                    rot_type_name(other)
                ))),
            }
        }

        pub fn rot_result_map(ok: bool, value: Option<Value>, error: Option<Value>) -> Value {
            rot_map(vec![
                (Rc::from("ok"), Value::Bool(ok)),
                (Rc::from("value"), value.unwrap_or(Value::Null)),
                (Rc::from("error"), error.unwrap_or(Value::Null)),
            ])
        }

        pub fn rot_error_map(kind: &str, message: String, task: i64) -> Value {
            rot_map(vec![
                (Rc::from("kind"), rot_str(kind)),
                (Rc::from("message"), rot_string(message)),
                (Rc::from("task"), Value::Int(task)),
            ])
        }

        pub fn rot_cancelled_map(task: i64, reason: &str) -> Value {
            rot_map(vec![
                (Rc::from("kind"), rot_str("Cancelled")),
                (
                    Rc::from("message"),
                    rot_string(format!("task {} cancelled ({})", task, reason)),
                ),
                (Rc::from("task"), Value::Int(task)),
                (Rc::from("reason"), rot_str(reason)),
            ])
        }

        pub fn rot_channel_closed_map(channel: i64) -> Value {
            rot_map(vec![
                (Rc::from("kind"), rot_str("ChannelClosed")),
                (
                    Rc::from("message"),
                    rot_string(format!("channel {} is closed", channel)),
                ),
                (Rc::from("channel"), Value::Int(channel)),
            ])
        }

        /// Plain (non-suspend) closure launched as a coroutine: runs to
        /// completion in its first slice, like the VM.
        fn rot_plain_entry_step(frame: &mut RotFrame) -> Result<RotStep, Thrown> {
            let entry = frame.entry.take().unwrap_or(Value::Unit);
            Ok(RotStep::Done(rot_call(&entry, &[])?))
        }

        impl RotScheduler {
            pub fn new() -> RotScheduler {
                RotScheduler {
                    tasks: Vec::new(),
                    channels: Vec::new(),
                    tick: 0,
                    next_sequence: 1,
                    running: 0,
                    steps: 0,
                    budget_exceeded: false,
                    max_steps: 100_000,
                }
            }

            pub fn active_count(&self) -> i64 {
                self.tasks.iter().filter(|task| !task.state.is_finished()).count() as i64
            }

            fn task(&self, id: i64) -> Option<&RotTask> {
                if id < 1 {
                    None
                } else {
                    self.tasks.get((id - 1) as usize)
                }
            }

            fn task_mut(&mut self, id: i64) -> Option<&mut RotTask> {
                if id < 1 {
                    None
                } else {
                    self.tasks.get_mut((id - 1) as usize)
                }
            }

            pub fn spawn(&mut self, entry: Value, parent: i64, kind: RotTaskKind) -> i64 {
                let id = self.tasks.len() as i64 + 1;
                let name = match &entry {
                    Value::Fn(closure) => closure.name.to_string(),
                    _ => "<closure>".to_string(),
                };
                let sequence = self.next_sequence;
                self.next_sequence += 1;
                self.tasks.push(RotTask {
                    id,
                    parent,
                    kind,
                    name,
                    state: RotTaskState::Ready,
                    wait: None,
                    wake_tick: self.tick,
                    sequence,
                    started: false,
                    result: None,
                    pending: None,
                    cancel_requested: false,
                    cancel_reason: "cancelled".to_string(),
                    children: Vec::new(),
                    resume: None,
                    stack: Vec::new(),
                    entry: Some(entry),
                });
                if let Some(parent_task) = self.task_mut(parent) {
                    parent_task.children.push(id);
                }
                id
            }

            pub fn cancel(&mut self, id: i64, reason: &str) -> bool {
                match self.task(id) {
                    None => false,
                    Some(task) if task.state.is_finished() => false,
                    Some(_) => {
                        self.cancel_task(id, reason);
                        true
                    }
                }
            }

            pub fn cancel_all(&mut self, reason: &str) -> i64 {
                let roots: Vec<i64> = self
                    .tasks
                    .iter()
                    .filter(|task| !task.state.is_finished() && task.parent == 0)
                    .map(|task| task.id)
                    .collect();
                let mut count = 0i64;
                for id in roots {
                    if self.task(id).map(|task| !task.state.is_finished()).unwrap_or(false) {
                        count += self.count_active(id);
                        self.cancel_task(id, reason);
                    }
                }
                let orphans: Vec<i64> = self
                    .tasks
                    .iter()
                    .filter(|task| !task.state.is_finished())
                    .map(|task| task.id)
                    .collect();
                for id in orphans {
                    count += 1;
                    self.cancel_task(id, reason);
                }
                count
            }

            fn count_active(&self, id: i64) -> i64 {
                match self.task(id) {
                    None => 0,
                    Some(task) => {
                        let own = if task.state.is_finished() { 0 } else { 1 };
                        own + task
                            .children
                            .iter()
                            .map(|child| self.count_active(*child))
                            .sum::<i64>()
                    }
                }
            }

            pub fn state_name(&self, id: i64) -> String {
                match self.task(id) {
                    None => "unknown".to_string(),
                    Some(task) => {
                        if task.cancel_requested && !task.state.is_finished() {
                            "cancelling".to_string()
                        } else {
                            task.state.script_name().to_string()
                        }
                    }
                }
            }

            pub fn new_channel(&mut self, capacity: i64) -> Result<Value, Thrown> {
                if !(0..=1_000_000).contains(&capacity) {
                    return Err(rot_type_error(format!(
                        "channel capacity must be in 0..1000000, got {}",
                        capacity
                    )));
                }
                self.channels.push(RotChannel {
                    capacity: capacity as usize,
                    buffer: VecDeque::new(),
                    send_waiters: VecDeque::new(),
                    receive_waiters: VecDeque::new(),
                    closed: false,
                });
                Ok(Value::Int(self.channels.len() as i64))
            }

            fn channel_mut(&mut self, id: i64) -> Option<&mut RotChannel> {
                if id < 1 {
                    None
                } else {
                    self.channels.get_mut((id - 1) as usize)
                }
            }

            pub fn close_channel(&mut self, id: i64) -> Result<Value, Thrown> {
                let (senders, receivers) = {
                    let channel = match self.channel_mut(id) {
                        None => {
                            return Err(rot_type_error(format!("unknown channel {}", id)));
                        }
                        Some(channel) => channel,
                    };
                    if channel.closed {
                        return Ok(Value::Bool(false));
                    }
                    channel.closed = true;
                    let senders: Vec<i64> = channel.send_waiters.drain(..).collect();
                    let receivers: Vec<i64> = if channel.buffer.is_empty() {
                        channel.receive_waiters.drain(..).collect()
                    } else {
                        Vec::new()
                    };
                    (senders, receivers)
                };
                for sender in senders {
                    self.wake(sender, Err(Thrown(rot_channel_closed_map(id))));
                }
                for receiver in receivers {
                    self.wake(receiver, Err(Thrown(rot_channel_closed_map(id))));
                }
                Ok(Value::Bool(true))
            }

            pub fn try_send(&mut self, id: i64, value: Value) -> Result<Value, Thrown> {
                let receiver = {
                    let channel = match self.channel_mut(id) {
                        None => {
                            return Err(rot_type_error(format!("unknown channel {}", id)));
                        }
                        Some(channel) => channel,
                    };
                    if channel.closed {
                        return Ok(Value::Bool(false));
                    }
                    match channel.receive_waiters.pop_front() {
                        Some(receiver) => Some(receiver),
                        None => {
                            if channel.buffer.len() < channel.capacity {
                                channel.buffer.push_back(value.clone());
                                return Ok(Value::Bool(true));
                            }
                            return Ok(Value::Bool(false));
                        }
                    }
                };
                if let Some(receiver) = receiver {
                    self.wake(receiver, Ok(value));
                }
                Ok(Value::Bool(true))
            }

            pub fn try_receive(&mut self, id: i64) -> Result<Value, Thrown> {
                if id < 1 || (id as usize) > self.channels.len() {
                    return Err(rot_type_error(format!("unknown channel {}", id)));
                }
                match self.poll_channel(id) {
                    Some(value) => Ok(rot_result_map(true, Some(value), None)),
                    None => Ok(rot_result_map(
                        false,
                        None,
                        Some(rot_error_map(
                            "ChannelEmpty",
                            format!("channel {} has no value ready", id),
                            0,
                        )),
                    )),
                }
            }

            /// Takes one value from a channel, waking a blocked sender.
            fn poll_channel(&mut self, id: i64) -> Option<Value> {
                let (value, wake_sender) = {
                    let channel = self.channel_mut(id)?;
                    if let Some(value) = channel.buffer.pop_front() {
                        let mut wake_sender = None;
                        if let Some(sender_id) = channel.send_waiters.pop_front() {
                            wake_sender = Some(sender_id);
                        }
                        (Some(value), wake_sender)
                    } else if let Some(sender_id) = channel.send_waiters.pop_front() {
                        (None, Some(sender_id))
                    } else {
                        return None;
                    }
                };
                // A blocked sender's value moves into the buffer (or is
                // handed over directly on a rendezvous channel).
                let mut handed_over = None;
                if let Some(sender_id) = wake_sender {
                    let sent = match self.task_mut(sender_id) {
                        Some(sender) => match sender.wait.take() {
                            Some(RotWait::ChannelSend { value, .. }) => Some(value),
                            other => {
                                sender.wait = other;
                                None
                            }
                        },
                        None => None,
                    };
                    if let Some(sent) = sent {
                        if value.is_some() {
                            if let Some(channel) = self.channel_mut(id) {
                                channel.buffer.push_back(sent);
                            }
                        } else {
                            handed_over = Some(sent);
                        }
                        self.wake(sender_id, Ok(Value::Unit));
                    }
                }
                // Receivers observe the close only once the buffer is
                // truly empty, after a blocked sender refilled it.
                let closed_receivers: Vec<i64> = match self.channel_mut(id) {
                    Some(channel) if channel.closed && channel.buffer.is_empty() => {
                        channel.receive_waiters.drain(..).collect()
                    }
                    _ => Vec::new(),
                };
                for receiver in closed_receivers {
                    self.wake(receiver, Err(Thrown(rot_channel_closed_map(id))));
                }
                value.or(handed_over)
            }

            fn wake(&mut self, id: i64, resume: Result<Value, Thrown>) {
                let sequence = self.next_sequence;
                self.next_sequence += 1;
                let tick = self.tick;
                if let Some(task) = self.task_mut(id) {
                    if task.state.is_finished() {
                        return;
                    }
                    task.wait = None;
                    task.state = RotTaskState::Ready;
                    task.wake_tick = tick;
                    task.resume = Some(resume);
                    task.sequence = sequence;
                }
            }

            fn promote_due(&mut self) {
                let tick = self.tick;
                for task in self.tasks.iter_mut() {
                    let due = match &task.wait {
                        Some(RotWait::UntilTick(wake)) => *wake <= tick,
                        _ => false,
                    };
                    if due && task.state == RotTaskState::Waiting {
                        task.wait = None;
                        task.state = RotTaskState::Ready;
                        task.resume = Some(Ok(Value::Unit));
                    }
                }
            }

            fn expire_timeouts(&mut self) {
                let tick = self.tick;
                let expired: Vec<(i64, i64)> = self
                    .tasks
                    .iter()
                    .filter_map(|task| match &task.wait {
                        Some(RotWait::AwaitTask {
                            task: target,
                            deadline: Some(deadline),
                            ..
                        }) if task.state == RotTaskState::Waiting && *deadline <= tick => {
                            Some((task.id, *target))
                        }
                        _ => None,
                    })
                    .collect();
                for (waiter, target) in expired {
                    self.cancel(target, "timeout");
                    self.wake(waiter, Ok(Value::Null));
                }
            }

            pub fn run_ready(&mut self) {
                self.steps = 0;
                self.budget_exceeded = false;
                self.promote_due();
                self.run_loop();
            }

            pub fn advance(&mut self, ticks: i64) {
                self.steps = 0;
                self.budget_exceeded = false;
                self.promote_due();
                self.run_loop();
                let mut remaining = ticks.max(0);
                while remaining > 0 {
                    if self.budget_exceeded {
                        break;
                    }
                    self.tick += 1;
                    self.expire_timeouts();
                    self.promote_due();
                    self.run_loop();
                    remaining -= 1;
                }
            }

            pub fn run_until_idle(&mut self, max_ticks: i64) {
                let mut elapsed = 0i64;
                self.advance(0);
                while self.active_count() > 0 && elapsed < max_ticks && !self.budget_exceeded {
                    let next_wake = self
                        .tasks
                        .iter()
                        .filter(|task| task.state == RotTaskState::Waiting)
                        .filter_map(|task| match &task.wait {
                            Some(RotWait::UntilTick(wake)) => Some(*wake),
                            Some(RotWait::AwaitTask { deadline, .. }) => *deadline,
                            _ => None,
                        })
                        .min();
                    match next_wake {
                        None => {
                            if !self
                                .tasks
                                .iter()
                                .any(|task| task.state == RotTaskState::Ready)
                            {
                                break;
                            }
                            self.advance(0);
                        }
                        Some(wake) => {
                            let jump = (wake - self.tick).max(1).min(max_ticks - elapsed);
                            self.advance(jump);
                            elapsed += jump;
                        }
                    }
                }
            }

            fn run_loop(&mut self) {
                loop {
                    let next = self
                        .tasks
                        .iter()
                        .filter(|task| task.state == RotTaskState::Ready)
                        .min_by_key(|task| (task.wake_tick, task.sequence))
                        .map(|task| task.id);
                    let next = match next {
                        None => return,
                        Some(id) => id,
                    };
                    if self.steps >= self.max_steps {
                        self.budget_exceeded = true;
                        return;
                    }
                    self.step_task(next);
                    self.promote_due();
                }
            }

            /// Runs one slice of a task. The frame stack is taken out of
            /// the scheduler while script code runs, so intrinsics the
            /// script calls (launch, channel, cancelTask, ...) can borrow
            /// the scheduler again without aliasing the running task.
            fn step_task(&mut self, id: i64) {
                self.steps += 1;
                let (mut stack, entry, resume, started) = {
                    let task = match self.task_mut(id) {
                        None => return,
                        Some(task) => task,
                    };
                    task.state = RotTaskState::Running;
                    (
                        std::mem::take(&mut task.stack),
                        task.entry.take(),
                        task.resume.take(),
                        task.started,
                    )
                };
                if let Some(task) = self.task_mut(id) {
                    task.started = true;
                }
                self.running = id;
                ROT_CURRENT_TASK.with(|cell| cell.set(id));
                let outcome = rot_run_task_slice(&mut stack, entry, resume, started);
                ROT_CURRENT_TASK.with(|cell| cell.set(0));
                // Script intrinsics may have re-entered the scheduler
                // during the slice (spawn/cancel/channel ops); the task
                // record itself was not aliased because its frame stack
                // was taken out above.
                self.running = 0;
                if let Some(task) = self.task_mut(id) {
                    task.stack = stack;
                }
                match outcome {
                    RotSliceOutcome::Completed(result) => self.finish_from_run(id, result),
                    RotSliceOutcome::Suspended(request) => {
                        let cancel_requested = self
                            .task(id)
                            .map(|task| task.cancel_requested)
                            .unwrap_or(false);
                        if cancel_requested {
                            let reason = self
                                .task(id)
                                .map(|task| task.cancel_reason.clone())
                                .unwrap_or_else(|| "cancelled".to_string());
                            let sequence = self.next_sequence;
                            self.next_sequence += 1;
                            if let Some(task) = self.task_mut(id) {
                                task.cancel_requested = false;
                                task.state = RotTaskState::Ready;
                                task.resume =
                                    Some(Err(Thrown(rot_cancelled_map(id, &reason))));
                                task.sequence = sequence;
                            }
                        } else {
                            self.suspend_task(id, request);
                        }
                    }
                }
            }

            fn suspend_task(&mut self, id: i64, request: RotRequest) {
                match request {
                    RotRequest::Delay(ticks) => {
                        let wake = self.tick + ticks.max(0);
                        let sequence = self.next_sequence;
                        self.next_sequence += 1;
                        if let Some(task) = self.task_mut(id) {
                            task.wait = Some(RotWait::UntilTick(wake));
                            task.wake_tick = wake;
                            task.state = RotTaskState::Waiting;
                            task.sequence = sequence;
                        }
                    }
                    RotRequest::Yield => {
                        let tick = self.tick;
                        let sequence = self.next_sequence;
                        self.next_sequence += 1;
                        if let Some(task) = self.task_mut(id) {
                            task.wait = Some(RotWait::UntilTick(tick));
                            task.wake_tick = tick;
                            task.state = RotTaskState::Waiting;
                            task.sequence = sequence;
                        }
                    }
                    RotRequest::Await(target, as_result, deadline_ticks) => {
                        let target_state = self.task(target).map(|task| task.state);
                        match target_state {
                            None => {
                                let thrown = rot_error_map(
                                    "UnknownTask",
                                    format!("await of unknown task {}", target),
                                    target,
                                );
                                self.wake(id, Err(Thrown(thrown)));
                            }
                            Some(state) if state.is_finished() => {
                                self.deliver_await(id, target, as_result);
                            }
                            Some(_) if target == id => {
                                let thrown = rot_error_map(
                                    "SelfAwait",
                                    "a coroutine cannot await itself".to_string(),
                                    id,
                                );
                                self.wake(id, Err(Thrown(thrown)));
                            }
                            Some(_) => {
                                let deadline =
                                    deadline_ticks.map(|ticks| self.tick + ticks.max(0));
                                if let Some(task) = self.task_mut(id) {
                                    task.wait = Some(RotWait::AwaitTask {
                                        task: target,
                                        as_result,
                                        deadline,
                                    });
                                    task.state = RotTaskState::Waiting;
                                }
                            }
                        }
                    }
                    RotRequest::JoinAll(task_ids) => {
                        let unknown = task_ids
                            .iter()
                            .copied()
                            .find(|target| self.task(*target).is_none());
                        match unknown {
                            Some(unknown) => {
                                let thrown = rot_error_map(
                                    "UnknownTask",
                                    format!("joinAll of unknown task {}", unknown),
                                    unknown,
                                );
                                self.wake(id, Err(Thrown(thrown)));
                            }
                            None => {
                                let all_finished = task_ids.iter().all(|target| {
                                    self.task(*target)
                                        .map(|task| task.state.is_finished())
                                        .unwrap_or(false)
                                });
                                if all_finished {
                                    self.deliver_join_all(id, &task_ids);
                                } else if let Some(task) = self.task_mut(id) {
                                    task.wait = Some(RotWait::JoinAll(task_ids));
                                    task.state = RotTaskState::Waiting;
                                }
                            }
                        }
                    }
                    RotRequest::Send(channel_id, value) => {
                        enum SendOutcome {
                            Unknown,
                            Closed,
                            Receiver(i64),
                            Buffered,
                            Block,
                        }
                        let outcome = {
                            match self.channel_mut(channel_id) {
                                None => SendOutcome::Unknown,
                                Some(channel) => {
                                    if channel.closed {
                                        SendOutcome::Closed
                                    } else if let Some(receiver) =
                                        channel.receive_waiters.pop_front()
                                    {
                                        SendOutcome::Receiver(receiver)
                                    } else if channel.buffer.len() < channel.capacity {
                                        channel.buffer.push_back(value.clone());
                                        SendOutcome::Buffered
                                    } else {
                                        channel.send_waiters.push_back(id);
                                        SendOutcome::Block
                                    }
                                }
                            }
                        };
                        match outcome {
                            SendOutcome::Unknown => {
                                let thrown = rot_error_map(
                                    "UnknownChannel",
                                    format!("send on unknown channel {}", channel_id),
                                    0,
                                );
                                self.wake(id, Err(Thrown(thrown)));
                            }
                            SendOutcome::Closed => {
                                self.wake(
                                    id,
                                    Err(Thrown(rot_channel_closed_map(channel_id))),
                                );
                            }
                            SendOutcome::Receiver(receiver) => {
                                self.wake(receiver, Ok(value));
                                self.wake(id, Ok(Value::Unit));
                            }
                            SendOutcome::Buffered => {
                                self.wake(id, Ok(Value::Unit));
                            }
                            SendOutcome::Block => {
                                if let Some(task) = self.task_mut(id) {
                                    task.wait = Some(RotWait::ChannelSend {
                                        channel: channel_id,
                                        value,
                                    });
                                    task.state = RotTaskState::Waiting;
                                }
                            }
                        }
                    }
                    RotRequest::Receive(channel_id) => {
                        if channel_id < 1 || (channel_id as usize) > self.channels.len() {
                            let thrown = rot_error_map(
                                "UnknownChannel",
                                format!("receive on unknown channel {}", channel_id),
                                0,
                            );
                            self.wake(id, Err(Thrown(thrown)));
                            return;
                        }
                        match self.poll_channel(channel_id) {
                            Some(value) => self.wake(id, Ok(value)),
                            None => {
                                let closed = self
                                    .channel_mut(channel_id)
                                    .map(|channel| channel.closed)
                                    .unwrap_or(false);
                                if closed {
                                    self.wake(
                                        id,
                                        Err(Thrown(rot_channel_closed_map(channel_id))),
                                    );
                                } else {
                                    if let Some(channel) = self.channel_mut(channel_id) {
                                        channel.receive_waiters.push_back(id);
                                    }
                                    if let Some(task) = self.task_mut(id) {
                                        task.wait = Some(RotWait::ChannelReceive {
                                            channel: channel_id,
                                        });
                                        task.state = RotTaskState::Waiting;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            fn finish_from_run(&mut self, id: i64, result: Result<Value, Thrown>) {
                let rethrew_cancellation = match &result {
                    Err(Thrown(Value::Map(entries))) => {
                        matches!(rot_map_get(entries, "kind"), Some(Value::Str(kind)) if &**kind == "Cancelled")
                    }
                    _ => false,
                };
                let cancel_requested = self
                    .task(id)
                    .map(|task| task.cancel_requested)
                    .unwrap_or(false);
                if cancel_requested && (result.is_ok() || rethrew_cancellation) {
                    if let Some(task) = self.task_mut(id) {
                        task.cancel_requested = false;
                    }
                    self.finish_task(id, None, true);
                    return;
                }
                if let Some(task) = self.task_mut(id) {
                    task.cancel_requested = false;
                }
                self.finish_task(id, Some(result), false);
            }

            fn finish_task(
                &mut self,
                id: i64,
                result: Option<Result<Value, Thrown>>,
                cancelled: bool,
            ) {
                let (active_children, all_children_finished) = match self.task(id) {
                    None => return,
                    Some(task) => {
                        if task.state.is_finished() {
                            return;
                        }
                        let active: Vec<i64> = task
                            .children
                            .iter()
                            .copied()
                            .filter(|child| {
                                self.task(*child)
                                    .map(|child_task| !child_task.state.is_finished())
                                    .unwrap_or(false)
                            })
                            .collect();
                        let all_finished = task.children.iter().all(|child| {
                            self.task(*child)
                                .map(|child_task| child_task.state.is_finished())
                                .unwrap_or(true)
                        });
                        (active, all_finished)
                    }
                };
                if !active_children.is_empty() {
                    let reason = self
                        .task(id)
                        .map(|task| task.cancel_reason.clone())
                        .unwrap_or_else(|| "cancelled".to_string());
                    if let Some(task) = self.task_mut(id) {
                        task.pending = result.clone();
                        if cancelled {
                            task.cancel_requested = true;
                        }
                        task.state = RotTaskState::WaitingChildren;
                        task.wait = Some(RotWait::Children);
                    }
                    if cancelled || matches!(result, Some(Err(_))) {
                        for child in active_children {
                            self.cancel_task(
                                child,
                                if cancelled { &reason } else { "parent failed" },
                            );
                        }
                    }
                    if all_children_finished {
                        let pending = self.task_mut(id).and_then(|task| task.pending.take());
                        self.finalize_task(id, pending, cancelled);
                    }
                    return;
                }
                self.finalize_task(id, result, cancelled);
            }

            fn finalize_task(
                &mut self,
                id: i64,
                result: Option<Result<Value, Thrown>>,
                cancelled: bool,
            ) {
                let reason = match self.task_mut(id) {
                    None => return,
                    Some(task) => {
                        if task.state.is_finished() {
                            return;
                        }
                        task.wait = None;
                        task.pending = None;
                        task.stack.clear();
                        task.cancel_reason.clone()
                    }
                };
                if let Some(task) = self.task_mut(id) {
                    if cancelled {
                        task.state = RotTaskState::Cancelled;
                        task.result =
                            Some(Err(Thrown(rot_cancelled_map(id, &reason))));
                    } else {
                        match result {
                            Some(Ok(value)) => {
                                task.state = RotTaskState::Completed;
                                task.result = Some(Ok(value));
                            }
                            Some(Err(thrown)) => {
                                task.state = RotTaskState::Failed;
                                task.result = Some(Err(thrown));
                            }
                            None => {
                                task.state = RotTaskState::Failed;
                                task.result = Some(Err(rot_type_error(
                                    "coroutine finished without a result".to_string(),
                                )));
                            }
                        }
                    }
                }
                self.notify_waiters(id);
                self.notify_parent(id);
            }

            fn notify_waiters(&mut self, finished: i64) {
                let waiters: Vec<i64> = self
                    .tasks
                    .iter()
                    .filter(|task| task.state == RotTaskState::Waiting)
                    .filter_map(|task| match &task.wait {
                        Some(RotWait::AwaitTask { task: target, .. })
                            if *target == finished =>
                        {
                            Some(task.id)
                        }
                        Some(RotWait::JoinAll(ids))
                            if ids.contains(&finished)
                                && ids.iter().all(|target| {
                                    self.task(*target)
                                        .map(|other| other.state.is_finished())
                                        .unwrap_or(false)
                                }) =>
                        {
                            Some(task.id)
                        }
                        _ => None,
                    })
                    .collect();
                for waiter in waiters {
                    let wait = self.task(waiter).and_then(|task| match &task.wait {
                        Some(RotWait::AwaitTask {
                            task: target,
                            as_result,
                            ..
                        }) => Some((*target, *as_result, None)),
                        Some(RotWait::JoinAll(ids)) => Some((0, false, Some(ids.clone()))),
                        _ => None,
                    });
                    match wait {
                        Some((target, as_result, None)) => {
                            self.deliver_await(waiter, target, as_result)
                        }
                        Some((_, _, Some(ids))) => self.deliver_join_all(waiter, &ids),
                        None => {}
                    }
                }
            }

            fn notify_parent(&mut self, finished: i64) {
                let (parent_id, kind, state, result) = match self.task(finished) {
                    None => return,
                    Some(task) => (task.parent, task.kind, task.state, task.result.clone()),
                };
                let parent_state = match self.task(parent_id) {
                    None => return,
                    Some(parent) => {
                        if parent.state.is_finished() {
                            return;
                        }
                        parent.state
                    }
                };
                if state == RotTaskState::Failed && kind == RotTaskKind::Launch {
                    let siblings: Vec<i64> = self
                        .task(parent_id)
                        .map(|parent| {
                            parent
                                .children
                                .iter()
                                .copied()
                                .filter(|child| {
                                    *child != finished
                                        && self
                                            .task(*child)
                                            .map(|sibling| !sibling.state.is_finished())
                                            .unwrap_or(false)
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    for sibling in siblings {
                        self.cancel_task(sibling, "sibling failed");
                    }
                    if parent_state == RotTaskState::WaitingChildren {
                        if let Some(parent) = self.task_mut(parent_id) {
                            parent.pending = result;
                        }
                        if self.children_all_finished(parent_id) {
                            let pending =
                                self.task_mut(parent_id).and_then(|task| task.pending.take());
                            self.finalize_task(parent_id, pending, false);
                        }
                    } else if parent_id != self.running {
                        self.remove_from_channel_waiters(parent_id);
                        if let Some(parent) = self.task_mut(parent_id) {
                            parent.wait = None;
                        }
                        self.finish_task(parent_id, result, false);
                    } else if let Some(parent) = self.task_mut(parent_id) {
                        parent.pending = result;
                        parent.cancel_requested = false;
                    }
                    return;
                }
                if parent_state == RotTaskState::WaitingChildren
                    && self.children_all_finished(parent_id)
                {
                    let was_cancelled = self
                        .task(parent_id)
                        .map(|task| task.cancel_requested)
                        .unwrap_or(false);
                    if let Some(parent) = self.task_mut(parent_id) {
                        parent.cancel_requested = false;
                    }
                    let pending = self.task_mut(parent_id).and_then(|task| task.pending.take());
                    self.finalize_task(parent_id, pending, was_cancelled);
                }
            }

            fn children_all_finished(&self, id: i64) -> bool {
                self.task(id)
                    .map(|task| {
                        task.children.iter().all(|child| {
                            self.task(*child)
                                .map(|child_task| child_task.state.is_finished())
                                .unwrap_or(true)
                        })
                    })
                    .unwrap_or(true)
            }

            fn cancel_task(&mut self, id: i64, reason: &str) {
                let (state, started, children) = match self.task(id) {
                    None => return,
                    Some(task) => {
                        if task.state.is_finished() {
                            return;
                        }
                        (task.state, task.started, task.children.clone())
                    }
                };
                if let Some(task) = self.task_mut(id) {
                    task.cancel_reason = reason.to_string();
                }
                if id == self.running {
                    if let Some(task) = self.task_mut(id) {
                        task.cancel_requested = true;
                    }
                    return;
                }
                for child in children {
                    let active = self
                        .task(child)
                        .map(|child_task| !child_task.state.is_finished())
                        .unwrap_or(false);
                    if active {
                        self.cancel_task(child, reason);
                    }
                }
                self.remove_from_channel_waiters(id);
                if let Some(task) = self.task_mut(id) {
                    task.wait = None;
                }
                if !started {
                    self.finalize_task(id, None, true);
                } else if state == RotTaskState::WaitingChildren {
                    if let Some(task) = self.task_mut(id) {
                        task.cancel_requested = true;
                    }
                } else {
                    let sequence = self.next_sequence;
                    self.next_sequence += 1;
                    let tick = self.tick;
                    if let Some(task) = self.task_mut(id) {
                        task.state = RotTaskState::Ready;
                        task.wake_tick = tick;
                        task.resume =
                            Some(Err(Thrown(rot_cancelled_map(id, reason))));
                        task.cancel_requested = true;
                        task.sequence = sequence;
                    }
                }
            }

            fn remove_from_channel_waiters(&mut self, id: i64) {
                let wait = self.task(id).and_then(|task| match &task.wait {
                    Some(RotWait::ChannelSend { channel, .. }) => Some((*channel, true)),
                    Some(RotWait::ChannelReceive { channel }) => Some((*channel, false)),
                    _ => None,
                });
                if let Some((channel_id, is_send)) = wait {
                    if let Some(channel) = self.channel_mut(channel_id) {
                        if is_send {
                            channel.send_waiters.retain(|waiter| *waiter != id);
                        } else {
                            channel.receive_waiters.retain(|waiter| *waiter != id);
                        }
                    }
                }
            }

            fn deliver_await(&mut self, waiter: i64, finished: i64, as_result: bool) {
                let (state, result, reason) = match self.task(finished) {
                    None => return,
                    Some(task) => (task.state, task.result.clone(), task.cancel_reason.clone()),
                };
                if as_result {
                    let value = match state {
                        RotTaskState::Completed => rot_result_map(
                            true,
                            match result {
                                Some(Ok(value)) => Some(value),
                                _ => None,
                            },
                            None,
                        ),
                        RotTaskState::Cancelled => rot_result_map(
                            false,
                            None,
                            Some(rot_error_map(
                                "Cancelled",
                                format!("task {} cancelled", finished),
                                finished,
                            )),
                        ),
                        _ => {
                            let message = match &result {
                                Some(Err(thrown)) => {
                                    format!("Uncaught throw: {}", rot_render(&thrown.0))
                                }
                                _ => format!("task {} failed", finished),
                            };
                            rot_result_map(
                                false,
                                None,
                                Some(rot_error_map("Thrown", message, finished)),
                            )
                        }
                    };
                    self.wake(waiter, Ok(value));
                    return;
                }
                match state {
                    RotTaskState::Completed => {
                        let value = match result {
                            Some(Ok(value)) => value,
                            _ => Value::Unit,
                        };
                        self.wake(waiter, Ok(value));
                    }
                    RotTaskState::Cancelled => {
                        self.wake(
                            waiter,
                            Err(Thrown(rot_cancelled_map(finished, &reason))),
                        );
                    }
                    _ => {
                        let thrown = match result {
                            Some(Err(thrown)) => thrown,
                            _ => Thrown(rot_error_map(
                                "TaskFailed",
                                format!("task {} failed", finished),
                                finished,
                            )),
                        };
                        self.wake(waiter, Err(thrown));
                    }
                }
            }

            fn deliver_join_all(&mut self, waiter: i64, task_ids: &[i64]) {
                let failed = task_ids.iter().copied().find(|target| {
                    self.task(*target)
                        .map(|task| task.state == RotTaskState::Failed)
                        .unwrap_or(false)
                });
                let cancelled = task_ids.iter().copied().find(|target| {
                    self.task(*target)
                        .map(|task| task.state == RotTaskState::Cancelled)
                        .unwrap_or(false)
                });
                if let Some(failed) = failed {
                    self.deliver_await(waiter, failed, false);
                } else if let Some(cancelled) = cancelled {
                    self.deliver_await(waiter, cancelled, false);
                } else {
                    let values: Vec<Value> = task_ids
                        .iter()
                        .map(|target| match self.task(*target).and_then(|task| task.result.clone()) {
                            Some(Ok(value)) => value,
                            _ => Value::Unit,
                        })
                        .collect();
                    self.wake(waiter, Ok(rot_list(values)));
                }
            }

            /// First failed/cancelled task with no parent to report to,
            /// for the generated binary's exit path.
            pub fn root_failure(&self) -> Option<Value> {
                self.tasks
                    .iter()
                    .filter(|task| {
                        task.parent == 0
                            && matches!(
                                task.state,
                                RotTaskState::Failed | RotTaskState::Cancelled
                            )
                    })
                    .filter_map(|task| match &task.result {
                        Some(Err(thrown)) => Some(thrown.0.clone()),
                        _ => None,
                    })
                    .next()
            }

            /// Human-readable task tree for debugging and replay reports.
            pub fn describe(&self) -> String {
                let mut out = format!(
                    "scheduler tick={} active={}\n",
                    self.tick,
                    self.active_count()
                );
                for task in &self.tasks {
                    out.push_str(&format!(
                        "  #{} parent={} {} {} {}",
                        task.id,
                        task.parent,
                        match task.kind {
                            RotTaskKind::Root => "root",
                            RotTaskKind::Launch => "launch",
                            RotTaskKind::Async => "async",
                            RotTaskKind::Supervisor => "supervisor",
                        },
                        task.name,
                        task.state.script_name()
                    ));
                    if let Some(Ok(value)) = &task.result {
                        out.push_str(&format!(" value={}", rot_render(value)));
                    }
                    if let Some(Err(thrown)) = &task.result {
                        out.push_str(&format!(
                            " error=Uncaught throw: {}",
                            rot_render(&thrown.0)
                        ));
                    }
                    out.push('\n');
                }
                out
            }
        }

        pub enum RotSliceOutcome {
            Completed(Result<Value, Thrown>),
            Suspended(RotRequest),
        }

        /// Runs a task's frame stack until it completes, throws past the
        /// outermost handler, or suspends. Nested suspend calls push
        /// frames; thrown values route to the innermost live handler.
        pub fn rot_run_task_slice(
            stack: &mut Vec<(RotStepFn, RotFrame)>,
            entry: Option<Value>,
            resume: Option<Result<Value, Thrown>>,
            started: bool,
        ) -> RotSliceOutcome {
            if !started {
                let entry = entry.unwrap_or(Value::Unit);
                let initial = match &entry {
                    Value::Fn(closure) => match (closure.step, closure.make_frame) {
                        (Some(step), Some(make_frame)) => {
                            match make_frame(closure.captures.clone(), &[]) {
                                Ok(frame) => Ok((step, frame)),
                                Err(thrown) => Err(thrown),
                            }
                        }
                        _ => {
                            let mut frame = RotFrame::new(closure.name, Vec::new(), 0);
                            frame.entry = Some(entry.clone());
                            Ok((rot_plain_entry_step as RotStepFn, frame))
                        }
                    },
                    other => Err(rot_type_error(format!(
                        "Value of type {} is not callable",
                        rot_type_name(other)
                    ))),
                };
                match initial {
                    Ok(frame) => stack.push(frame),
                    Err(thrown) => return RotSliceOutcome::Completed(Err(thrown)),
                }
            }
            if let Some(resume) = resume {
                if let Some((_, frame)) = stack.last_mut() {
                    frame.resume = Some(resume);
                }
            }
            loop {
                let (step, frame) = match stack.last_mut() {
                    None => {
                        return RotSliceOutcome::Completed(Ok(Value::Unit));
                    }
                    Some(pair) => pair,
                };
                match step(frame) {
                    Ok(RotStep::Done(value)) => {
                        stack.pop();
                        match stack.last_mut() {
                            None => {
                                return RotSliceOutcome::Completed(Ok(value));
                            }
                            Some((_, caller)) => {
                                caller.resume = Some(Ok(value));
                            }
                        }
                    }
                    Ok(RotStep::Call(call)) => {
                        stack.push((call.step, call.frame));
                    }
                    Ok(RotStep::Suspend(request)) => {
                        return RotSliceOutcome::Suspended(request);
                    }
                    Err(thrown) => {
                        // Route to the innermost live handler, popping
                        // frames that have none.
                        loop {
                            match stack.last_mut() {
                                None => {
                                    return RotSliceOutcome::Completed(Err(thrown));
                                }
                                Some((_, frame)) => {
                                    if let Some(handler) = frame.handlers.pop() {
                                        frame.pc = handler.catch_pc;
                                        frame.caught = Some(thrown.0.clone());
                                        break;
                                    }
                                    stack.pop();
                                }
                            }
                        }
                    }
                }
            }
        }

        /// Runs [body] with the thread-local scheduler. Re-entrant from
        /// script intrinsics during a task slice (see ROT_SCHED): the
        /// box address is stable and accesses never overlap in time.
        pub fn rot_sched_with<T>(body: impl FnOnce(&mut RotScheduler) -> T) -> T {
            let ptr: *mut RotScheduler = ROT_SCHED.with(|cell| {
                // SAFETY: single-threaded thread-local; the slot borrow
                // ends before body runs, and the boxed scheduler never
                // moves, so the pointer stays valid across re-entry.
                let slot = unsafe { &mut *cell.get() };
                if slot.is_none() {
                    *slot = Some(Box::new(RotScheduler::new()));
                }
                slot.as_mut().unwrap().as_mut() as *mut RotScheduler
            });
            // SAFETY: see above; body may re-enter rot_sched_with, but
            // each access completes before the next begins.
            body(unsafe { &mut *ptr })
        }

        /// `launch`/`async`/`supervisorLaunch`: spawns a child of the
        /// running task (or a root from the initializer/main).
        pub fn rot_sched_spawn(callee: &Value, kind: i64) -> R {
            let kind = match kind {
                0 => RotTaskKind::Launch,
                1 => RotTaskKind::Async,
                _ => RotTaskKind::Supervisor,
            };
            let parent = rot_sched_current();
            let id = rot_sched_with(|sched| sched.spawn(callee.clone(), parent, kind));
            Ok(Value::Int(id))
        }

        /// `coroutineScope`/`withTimeout` child spawn; the caller then
        /// suspends awaiting the returned task id.
        pub fn rot_sched_spawn_scope(callee: &Value) -> Result<i64, Thrown> {
            let parent = rot_sched_current();
            Ok(rot_sched_with(|sched| {
                sched.spawn(callee.clone(), parent, RotTaskKind::Async)
            }))
        }

        /// Task id list operand of `joinAll`, VM-parity type errors.
        pub fn rot_task_id_list(value: &Value) -> Result<Vec<i64>, Thrown> {
            match value {
                Value::List(items) => items
                    .iter()
                    .map(|item| rot_sched_int(item, "joinAll"))
                    .collect(),
                other => Err(rot_type_error(format!(
                    "joinAll expects a List<Int>, got {}",
                    rot_type_name(other)
                ))),
            }
        }

        /// Launches a root coroutine (host entry, e.g. suspend main).
        pub fn rot_sched_spawn_root(callee: &Value) -> i64 {
            rot_sched_with(|sched| sched.spawn(callee.clone(), 0, RotTaskKind::Root))
        }

        /// Final result of a finished task, for host entry points.
        pub fn rot_sched_task_result(id: i64) -> R {
            rot_sched_with(|sched| match sched.task(id) {
                Some(task) => match &task.result {
                    Some(Ok(value)) => Ok(value.clone()),
                    Some(Err(thrown)) => Err(thrown.clone()),
                    None => Err(rot_type_error(format!(
                        "task {} has not finished (state {})",
                        id,
                        task.state.script_name()
                    ))),
                },
                None => Err(rot_type_error(format!("unknown task {}", id))),
            })
        }

        pub fn rot_sched_cancel(id: i64) -> bool {
            rot_sched_with(|sched| sched.cancel(id, "cancelled"))
        }

        pub fn rot_sched_state(id: i64) -> String {
            rot_sched_with(|sched| sched.state_name(id))
        }

        pub fn rot_sched_channel(capacity: i64) -> R {
            rot_sched_with(|sched| sched.new_channel(capacity))
        }

        pub fn rot_sched_close_channel(id: i64) -> R {
            rot_sched_with(|sched| sched.close_channel(id))
        }

        pub fn rot_sched_try_send(id: i64, value: Value) -> R {
            rot_sched_with(|sched| sched.try_send(id, value))
        }

        pub fn rot_sched_try_receive(id: i64) -> R {
            rot_sched_with(|sched| sched.try_receive(id))
        }

        /// Advances time by [ticks] (host game tick); returns active tasks.
        pub fn rot_sched_advance(ticks: i64) -> i64 {
            rot_sched_with(|sched| {
                sched.advance(ticks);
                sched.active_count()
            })
        }

        /// Runs ready tasks at the current tick; returns active tasks.
        pub fn rot_sched_run_ready() -> i64 {
            rot_sched_with(|sched| {
                sched.run_ready();
                sched.active_count()
            })
        }

        /// Advances until idle or [max_ticks] elapse; returns active tasks.
        pub fn rot_sched_run_until_idle(max_ticks: i64) -> i64 {
            rot_sched_with(|sched| {
                sched.run_until_idle(max_ticks);
                sched.active_count()
            })
        }

        /// First unreported root failure, for the binary exit path.
        pub fn rot_sched_root_failure() -> Option<Value> {
            rot_sched_with(|sched| sched.root_failure())
        }

        pub fn rot_sched_describe() -> String {
            rot_sched_with(|sched| sched.describe())
        }
        """.trimIndent() + "\n"
}
