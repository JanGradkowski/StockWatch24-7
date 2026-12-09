// Candle replay on the stock page (docs/charting-multichart-replay-sharing-plan.md §2.4, §5, §8): the replay bar, the
// ReplayController from chart-replay.js, the chart adapter that draws one candle more or less, and what the page sets
// aside while the chart stands on a past day. Loaded only while charts.replay.enabled is on.
(function (root) {
  'use strict';

  const Replay = root.StockWatchReplay;
  const i18n = () => root.StockWatchI18n;
  const clone = value => JSON.parse(JSON.stringify(value));

  /** Yesterday where candles complete (the server's schedule zone): the newest day a replay can stand on. */
  function latestReplayDay(now = new Date(), zone = 'Europe/Brussels') {
    const parts = {};
    new Intl.DateTimeFormat('en-US', {timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit'})
      .formatToParts(now).forEach(part => { parts[part.type] = part.value; });
    return Replay.addDays(`${parts.year}-${parts.month}-${parts.day}`, -1);
  }

  // ---- the drawing session (R3)

  /**
   * From here until exitDrawingSession nothing drawn is sent to the account and no alert follows the drawings.
   * Edits made just before are saved first (their one PUT goes out now); a 409 on that save starts a reload, which is
   * awaited, and its result is dropped by the store epoch once the session layer is in place.
   */
  async function enterDrawingSession({manager, alerts, store}) {
    alerts?.suspend();
    if (!manager) return;
    root.clearTimeout(manager.persistTimer);
    await manager.persist();
    await manager.store?.flush?.();
    if (manager.pendingReload) await manager.pendingReload;
    alerts?.unfollow(manager);
    await manager.useSessionLayer(store);
  }

  /**
   * The account's drawings come back. With Keep the session's drawings are added to them under new ids, in one
   * import. Alerts follow the drawings again only then, and resume last, without a sync of their own.
   */
  async function exitDrawingSession({manager, alerts, symbol, keep, headers, fetchImpl = root.fetch.bind(root)}) {
    let kept = 0;
    let failed = false;
    if (manager) {
      const drawings = keep && manager.inSessionLayer ? clone(manager.drawings) : [];
      await manager.restoreStore();
      if (drawings.length) {
        const fresh = drawings.slice(0, 200).map(drawing => ({...drawing, id: root.StockWatchDrawing.createId()}));
        try {
          const response = await fetchImpl(`/api/chart-state/drawings/import?symbol=${encodeURIComponent(symbol)}`, {
            method: 'POST', credentials: 'same-origin', headers: headers(), body: JSON.stringify({drawings: fresh})
          });
          if (response.ok) {
            kept = fresh.length;
            await manager.reload();
          } else {
            failed = true;
          }
        } catch (error) {
          failed = true;
        }
      }
      alerts?.follow(manager, symbol);
    }
    alerts?.resume();
    return {kept, failed};
  }

  // ---- the chart adapter: one revealed candle more or less

  /**
   * What the controller draws with: a step adds the candle (price and volume) and its causal indicator values, and
   * records how many points each got; a step back pops exactly those.
   */
  function chartAdapter(view, page) {
    return {
      append(step) {
        const bar = view.appendReplayBar(step.bar);
        const manager = view.indicatorManager;
        const indicators = manager ? manager.revealStep(step.indicators, step.day) : {};
        view.replayDay = step.day;
        manager?.setReplayDay(step.day);
        manager?.replayBarsChanged();
        page.dayChanged?.(step.day);
        return {bar, indicators};
      },
      remove(counts, day) {
        view.popReplayBar(counts.bar);
        const manager = view.indicatorManager;
        view.replayDay = day;
        manager?.setReplayDay(day);
        manager?.unrevealStep(counts.indicators, day);
        manager?.replayBarsChanged();
        page.dayChanged?.(day);
      }
    };
  }

  /** The requests the controller sends: the next bars, and the values that must be calculated again. */
  function requests(view, page, controller, fetchImpl) {
    const json = (url, body) => fetchImpl(url, {method: 'POST', credentials: 'same-origin', headers: page.headers(), body: JSON.stringify(body)});
    return {
      async reveal({asOf, until}) {
        const manager = view.indicatorManager;
        const indicators = manager ? manager.requestBody(manager.withSources(manager.replayConfigs())) : [];
        const response = await json('/api/replay/reveal', {asOf, until,
          slots: [{symbol: page.symbol, interval: controller().interval, indicators}]});
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const body = await response.json();
        return body.slots?.[0] || {bars: [], indicators: [], nonCausal: [], through: until, truncated: false};
      },
      async recalculate(day) {
        const manager = view.indicatorManager;
        const candles = view.store.bars();
        if (!manager || !candles.length) return;
        const stale = new Set(manager.replayStaleIds(day));
        if (!stale.size) return;
        const configs = manager.withSources(manager.replayConfigs().filter(config => stale.has(config.id)));
        const visible = manager.visibleTimes();
        const interval = controller().interval;
        const response = await json('/api/replay/indicators', {asOf: day, slots: [{
          symbol: page.symbol, interval,
          from: candles[0].timestamp, to: candles[candles.length - 1].timestamp,
          visibleFrom: visible.from, visibleTo: visible.to, indicators: manager.requestBody(configs)
        }]});
        if (!response.ok) return;
        const body = await response.json();
        // Replay ended, stepped back past this day or moved to another interval while the answer was on its way.
        if (!manager.replayDay || day > manager.replayDay || manager.interval !== interval) return;
        manager.applyReplayViews(body.slots?.[0]?.indicators || [], day);
      }
    };
  }

  // ---- the page

  /**
   * page: {symbol, chartView, store, headers(), interval(), alerts, load(day), live(), dayChanged(day), reloadSplits(),
   * setAside(active), status(message), disable (a selector)}
   */
  function create(page, {documentRef = root.document, fetchImpl = root.fetch?.bind(root), now = () => new Date()} = {}) {
    const doc = documentRef;
    const button = doc.getElementById('candleReplayButton');
    const bar = doc.getElementById('candleReplayBar');
    if (!Replay || !button || !bar) return null;
    const view = page.chartView;
    const panel = bar.closest('.chart-wrapper') || doc.getElementById('priceChartPanel');
    const node = id => doc.getElementById(id);
    const nodes = {
      picker: node('candleReplayPicker'), date: node('candleReplayDate'), cancel: node('candleReplayCancel'),
      exit: node('candleReplayExit'), jump: node('candleReplayJump'), jumpForm: node('candleReplayJumpForm'),
      jumpDate: node('candleReplayJumpDate'), previous: node('candleReplayPrevious'), play: node('candleReplayPlay'),
      next: node('candleReplayNext'), speed: node('candleReplaySpeed'), day: node('candleReplayDay'),
      announce: node('candleReplayAnnounce'), message: node('candleReplayMessage'), retry: node('candleReplayRetry'),
      live: node('candleReplayLive'), keepDialog: node('candleReplayKeepDialog'), keepCount: node('candleReplayKeepCount')
    };
    const sessionKey = `stockwatch:replay-drawings:${page.symbol}`;
    let controller = null;
    let entered = false;
    let exiting = null;
    let held = [];
    let savedFeatures = null;
    let savedAlertRequest;
    let loadMessage = null;
    let splitsDay = null;
    let lastState = 'off';
    let announced = null;
    const calls = requests(view, page, () => controller, fetchImpl);

    function newController() {
      return new Replay.ReplayController({
        interval: page.interval(),
        latestDay: latestReplayDay(now()),
        load: async day => {
          loadMessage = null;
          view.replayDay = day;
          view.indicatorManager?.setReplayDay(day);
          view.indicatorManager?.hideReplayViewsAfter(day);
          try {
            await page.load(day);
          } catch (error) {
            loadMessage = error?.message || null;
            throw error;
          }
          splitsDay = day;
        },
        reveal: calls.reveal,
        view: chartAdapter(view, page),
        recalculate: calls.recalculate,
        needsRecalculation: () => (view.indicatorManager?.replayStaleIds().length || 0) > 0,
        onChange: render
      });
    }

    // ---- what the page sets aside while replaying

    function hold() {
      held.forEach(entry => { entry.element.disabled = true; });
    }

    function setAside() {
      held = page.disable ? [...doc.querySelectorAll(page.disable)].map(element => ({
        element, disabled: element.disabled, title: element.getAttribute('title')
      })) : [];
      held.forEach(({element}) => { element.title = i18n().t('replay.notAvailable'); });
      hold();
      // The assistant reads the page; an open conversation closes.
      const assistantPanel = doc.querySelector('.sw-assistant-panel');
      if (assistantPanel && !assistantPanel.hidden) doc.querySelector('[data-assistant-close]')?.click();
      const drawings = view.drawingManager;
      if (drawings) {
        savedFeatures = {alerts: drawings.features?.alerts, demoTrade: drawings.features?.demoTrade};
        drawings.setFeatures({alerts: false, demoTrade: false});
      }
      const manager = view.indicatorManager;
      if (manager) {
        savedAlertRequest = manager.onAlertRequest;
        manager.onAlertRequest = null;
        manager.onCalculationsChanged = () => {
          if (!controller || !replaying()) return;
          controller.rebuffer();
        };
        manager.replayStepsAfter = day => controller?.stepsAfter(day) || [];
      }
      page.setAside?.(true);
    }

    function restore() {
      held.forEach(({element, disabled, title}) => {
        element.disabled = disabled;
        if (title === null) element.removeAttribute('title'); else element.title = title;
      });
      held = [];
      if (view.drawingManager && savedFeatures) view.drawingManager.setFeatures(savedFeatures);
      savedFeatures = null;
      const manager = view.indicatorManager;
      if (manager) {
        manager.onAlertRequest = savedAlertRequest;
        manager.onCalculationsChanged = null;
        manager.replayStepsAfter = null;
      }
      page.setAside?.(false);
    }

    // ---- the replay bar

    function replaying() {
      return Boolean(controller) && !['off', 'selecting'].includes(controller.state);
    }

    function formatDay(day) {
      return i18n().date(new Date(`${day}T00:00:00Z`), {weekday: 'short', day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC'});
    }

    function setIcon(element, name) {
      if (!element || typeof root.StockWatchDrawingIcons === 'undefined') return;
      element.querySelector('svg')?.remove();
      element.append(root.StockWatchDrawingIcons.icon(name, 16));
    }

    function render(snapshot = controller?.snapshot() || {state: 'off'}) {
      const state = snapshot.state;
      const active = state !== 'off';
      bar.hidden = !active;
      bar.dataset.state = state;
      panel?.classList.toggle('is-candle-replay', active);
      button.setAttribute('aria-pressed', String(active));
      if (!active) {
        lastState = state;
        return;
      }
      if (replaying()) hold();
      const playing = state === 'playing';
      const label = i18n().t(playing ? 'replay.pause' : 'replay.play');
      nodes.play.setAttribute('aria-label', label);
      nodes.play.title = i18n().t(playing ? 'replay.pauseTitle' : 'replay.playTitle');
      nodes.play.setAttribute('aria-pressed', String(playing));
      if (playing !== (nodes.play.dataset.playing === 'true')) {
        nodes.play.dataset.playing = String(playing);
        setIcon(nodes.play, playing ? 'pause' : 'play');
      }
      const ready = ['paused', 'playing', 'ended'].includes(state);
      nodes.play.disabled = !(state === 'paused' || playing);
      nodes.next.disabled = !(state === 'paused' || playing);
      nodes.previous.disabled = !(snapshot.canStepBack && (ready || state === 'error'));
      nodes.speed.value = String(snapshot.speed || 1);
      const last = page.store.last();
      nodes.day.textContent = snapshot.day && last
        ? i18n().t('replay.dayLine', formatDay(snapshot.day), root.StockWatchChartInstance.formatPlainPrice(last.close))
        : i18n().t('replay.title');
      let message = '';
      if (state === 'loading') message = i18n().t('replay.loading');
      else if (state === 'ended') message = i18n().t('replay.ended');
      else if (state === 'error') message = snapshot.error === 'load' && loadMessage ? loadMessage : i18n().t('replay.revealFailed');
      nodes.message.textContent = message;
      nodes.retry.hidden = state !== 'error';
      // A polite announcement of D on a step by hand and on pause, not on every candle while playing.
      if (!playing && ready && snapshot.day && (snapshot.day !== announced || lastState === 'playing')) {
        announced = snapshot.day;
        if (nodes.announce) nodes.announce.textContent = nodes.day.textContent;
      }
      // Split markers are as of the day the replay rests on.
      if ((state === 'paused' || state === 'ended') && snapshot.day && snapshot.day !== splitsDay) {
        splitsDay = snapshot.day;
        void page.reloadSplits?.();
      }
      // Signal overlays load as of the day the replay rests on, and go when a step back passes their day.
      if (ready && snapshot.day) page.overlaysAt?.(snapshot.day, state);
      lastState = state;
    }

    // ---- entering, starting and leaving

    function defaultStartDay() {
      const candles = page.store.bars();
      const latest = latestReplayDay(now());
      if (!candles.length) return Replay.addDays(latest, -365);
      const candle = candles[Math.max(0, candles.length - 101)];
      const day = Replay.periodEnd(candle.timestamp, page.interval());
      return day < latest ? day : latest;
    }

    function select() {
      if (controller && controller.state !== 'off') return;
      controller = newController();
      controller.select();
      nodes.date.max = latestReplayDay(now());
      nodes.jumpDate.max = nodes.date.max;
      nodes.date.value = defaultStartDay();
      nodes.date.focus({preventScroll: true});
    }

    async function begin(day) {
      if (!controller || !Number.isFinite(Replay.dayStart(day))) return;
      if (!entered) {
        entered = true;
        setAside();
        const store = new root.StockWatchDrawing.SessionDrawingStore(sessionKey);
        store.clear();
        await enterDrawingSession({manager: view.drawingManager, alerts: page.alerts, store});
      }
      if (!controller) return;
      controller.interval = page.interval();
      await controller.start(day);
    }

    // 'keep', 'discard', or null to stay in replay (Stay in replay, or Esc).
    function askKeep(count) {
      const dialog = nodes.keepDialog;
      if (!dialog?.showModal) return Promise.resolve('discard');
      nodes.keepCount.textContent = i18n().plural('replay.keepCount', count, count);
      dialog.returnValue = '';
      return new Promise(resolve => {
        dialog.addEventListener('close', () => resolve(['keep', 'discard'].includes(dialog.returnValue) ? dialog.returnValue : null), {once: true});
        dialog.showModal();
      });
    }

    function exit() {
      if (exiting) return exiting;
      if (!controller) return Promise.resolve();
      exiting = (async () => {
        const wasEntered = entered;
        const manager = view.drawingManager;
        // The drawings are asked about before leaving, over the paused player, so staying changes nothing.
        const count = wasEntered && manager?.inSessionLayer ? manager.drawings.length : 0;
        let keep = false;
        if (count > 0) {
          controller.pause();
          const answer = await askKeep(count);
          if (!answer || !controller) return;
          keep = answer === 'keep';
        }
        controller.exit();
        controller = null;
        render({state: 'off'});
        if (!wasEntered) return;
        const result = await exitDrawingSession({manager, alerts: page.alerts, symbol: page.symbol, keep, headers: page.headers, fetchImpl});
        new root.StockWatchDrawing.SessionDrawingStore(sessionKey).clear();
        view.replayDay = null;
        view.indicatorManager?.setReplayDay(null);
        entered = false;
        restore();
        await page.live();
        if (result.failed) page.status?.(i18n().t('replay.keepFailed'));
        button.focus({preventScroll: true});
      })().finally(() => { exiting = null; });
      return exiting;
    }

    async function intervalChanged(interval) {
      if (!replaying()) return;
      controller.interval = interval;
      await controller.start(controller.day);
    }

    // ---- events

    button.addEventListener('click', () => {
      if (controller && controller.state !== 'off') void exit();
      else select();
    });
    nodes.picker.addEventListener('submit', event => {
      event.preventDefault();
      void begin(nodes.date.value);
    });
    nodes.cancel.addEventListener('click', () => {
      controller?.cancel();
      controller = null;
      render({state: 'off'});
      button.focus({preventScroll: true});
    });
    nodes.exit.addEventListener('click', () => void exit());
    nodes.live.addEventListener('click', () => void exit());
    nodes.jumpForm.addEventListener('submit', event => {
      event.preventDefault();
      nodes.jump.open = false;
      if (replaying() || controller?.state === 'error') void controller.start(nodes.jumpDate.value);
    });
    nodes.jump.addEventListener('toggle', () => {
      if (nodes.jump.open && controller?.day) nodes.jumpDate.value = controller.day;
    });
    nodes.previous.addEventListener('click', () => controller?.previous());
    nodes.next.addEventListener('click', () => controller?.next());
    nodes.play.addEventListener('click', () => controller?.toggle());
    nodes.speed.addEventListener('change', () => controller?.setSpeed(Number(nodes.speed.value)));
    nodes.retry.addEventListener('click', () => void controller?.retry());
    // Choosing the start: a click on a candle starts the replay at the end of that candle's period.
    view.chart?.subscribeClick?.(param => {
      if (controller?.state !== 'selecting' || param?.time == null) return;
      const key = root.StockWatchChartInstance.chartTimeKey(param.time);
      const seconds = Replay.dayStart(key);
      if (Number.isFinite(seconds)) void begin(Replay.periodEnd(seconds, page.interval()));
    });
    doc.addEventListener('keydown', event => {
      if (!controller) return;
      const action = Replay.keyAction(event);
      if (!action) return;
      if (action === 'cancel') {
        if (controller.state !== 'selecting') return;
        event.preventDefault();
        nodes.cancel.click();
        return;
      }
      if (!replaying()) return;
      event.preventDefault();
      if (action === 'next') controller.next();
      else if (action === 'previous') controller.previous();
      else controller.toggle();
    });
    ['play', 'previous', 'next', 'exit'].forEach(name => {
      if (!nodes[name].querySelector('svg')) setIcon(nodes[name], {play: 'play', previous: 'stepBack', next: 'stepForward', exit: 'close'}[name]);
    });

    return {
      replaying,
      intervalChanged,
      exit,
      select,
      begin,
      controller: () => controller,
      render
    };
  }

  const StockReplay = {create, latestReplayDay, enterDrawingSession, exitDrawingSession, chartAdapter, requests};
  if (typeof module !== 'undefined' && module.exports) module.exports = StockReplay;
  else root.StockWatchStockReplay = StockReplay;
})(typeof window === 'undefined' ? globalThis : window);
