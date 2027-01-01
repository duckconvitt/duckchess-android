(function() {
  "use strict";

  var bridgeToken = typeof window.__DUCK_BRIDGE_TOKEN__ === "string" ? window.__DUCK_BRIDGE_TOKEN__ : "";
  var lastBridgeIssue = null;
  try {
    delete window.__DUCK_BRIDGE_TOKEN__;
  } catch (e) {
    window.__DUCK_BRIDGE_TOKEN__ = undefined;
    lastBridgeIssue = e;
  }

  var MAX_MSG_CHARS = 4096;
  var worker = null;
  var workerBlobUrl = null;
  var usingJsFallback = false;
  var gotAnyUci = false;
  var terminated = false;
  var pendingCmds = [];
  var wasmFallbackTimer = null;

  function clampText(val) {
    var s = typeof val === "string" ? val : String(val == null ? "" : val);
    return s.length <= MAX_MSG_CHARS ? s : s.slice(0, MAX_MSG_CHARS);
  }

  function emitBooted() {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onBooted === "function") {
        window.DuckEngineBridge.onBooted(bridgeToken);
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function emitTier(tier) {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onEngineTier === "function") {
        window.DuckEngineBridge.onEngineTier(bridgeToken, clampText(tier));
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function emitLine(line) {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onUciLine === "function") {
        window.DuckEngineBridge.onUciLine(bridgeToken, clampText(line));
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function emitError(msg) {
    if (terminated) return;
    try {
      if (window.DuckEngineBridge && typeof window.DuckEngineBridge.onEngineError === "function") {
        window.DuckEngineBridge.onEngineError(bridgeToken, clampText(msg));
      }
    } catch (err) {
      lastBridgeIssue = err;
    }
  }

  function revokeBlobSafe() {
    if (workerBlobUrl) {
      try {
        URL.revokeObjectURL(workerBlobUrl);
      } catch (err) {
        lastBridgeIssue = err;
      }
      workerBlobUrl = null;
    }
  }

  function clearWasmFallbackTimer() {
    if (wasmFallbackTimer !== null) {
      clearTimeout(wasmFallbackTimer);
      wasmFallbackTimer = null;
    }
  }

  /**
   * Rewrites WASM Section id=5 (Memory Section) in-place to cap Emscripten's default
   * `maxPages = 32768` (`2.0 GB`) virtual reservation down to `64 MB..128 MB` on Android,
   * preventing 32-bit / low-RAM WebView renderer OOM kills while giving Stockfish 19 NNUE
   * plenty of headroom for its neural nets + 32 MB Hash table.
   */
  function capWasmMemoryBounds(rawBuffer, maxInitPages, maxAllowedPages) {
    try {
      var bytes = rawBuffer instanceof Uint8Array ? rawBuffer : new Uint8Array(rawBuffer);
      if (
        bytes.length < 32 ||
        bytes[0] !== 0x00 ||
        bytes[1] !== 0x61 ||
        bytes[2] !== 0x73 ||
        bytes[3] !== 0x6d
      ) {
        return bytes.buffer;
      }
      var off = 8;
      var readULEB = function() {
        var res = 0;
        var shift = 0;
        var b;
        do {
          b = bytes[off++];
          res |= (b & 0x7f) << shift;
          shift += 7;
        } while ((b & 0x80) && off < bytes.length);
        return res >>> 0;
      };
      var encodeULEB = function(val) {
        var out = [];
        var v = val >>> 0;
        do {
          var b = v & 0x7f;
          v >>>= 7;
          if (v !== 0) b |= 0x80;
          out.push(b);
        } while (v !== 0);
        return out;
      };

      while (off < bytes.length) {
        var secStart = off;
        var id = bytes[off++];
        var secSize = readULEB();
        var secEnd = off + secSize;
        if (secEnd > bytes.length) break;

        if (id === 5) {
          var memCount = readULEB();
          if (memCount === 1) {
            var flags = readULEB();
            var origInit = readULEB();
            var origMax = (flags & 1) ? readULEB() : 32768;
            var nextInit = Math.min(origInit, maxInitPages);
            var nextMax = Math.max(nextInit, Math.min(origMax, maxAllowedPages));

            if (nextInit < origInit || nextMax < origMax || !(flags & 1)) {
              var newPayload = encodeULEB(1)
                .concat(encodeULEB(1))
                .concat(encodeULEB(nextInit))
                .concat(encodeULEB(nextMax));
              var newSizeBytes = encodeULEB(newPayload.length);
              var out = new Uint8Array(
                secStart + 1 + newSizeBytes.length + newPayload.length + (bytes.length - secEnd)
              );
              out.set(bytes.subarray(0, secStart + 1), 0);
              var p = secStart + 1;
              out.set(newSizeBytes, p);
              p += newSizeBytes.length;
              out.set(newPayload, p);
              p += newPayload.length;
              out.set(bytes.subarray(secEnd), p);
              return out.buffer;
            }
          }
          break;
        }
        off = secEnd;
      }
      return bytes.buffer;
    } catch (err) {
      lastBridgeIssue = err;
      return rawBuffer instanceof ArrayBuffer ? rawBuffer : rawBuffer.buffer;
    }
  }

  function buildPreloadedWasmWorkerCode(wasmJsText) {
    var prelude = [
      "var __PRELOADED_WASM__ = null;",
      "var __EARLY_MSGS__ = [];",
      "self.addEventListener('unhandledrejection', function(ev) {",
      "  var reason = ev && ev.reason ? (ev.reason.message || String(ev.reason)) : 'wasm rejection';",
      "  try { self.postMessage('__duck_wasm_rejected__:' + reason); } catch (e) {}",
      "});",
      "if (typeof WebAssembly === 'object' && typeof WebAssembly.instantiate === 'function') {",
      "  WebAssembly.instantiateStreaming = function(source, importObject) {",
      "    return Promise.resolve(source)",
      "      .then(function(resp) { return resp.arrayBuffer(); })",
      "      .then(function(ab) { return WebAssembly.instantiate(ab, importObject); });",
      "  };",
      "}",
      "var __ORIG_FETCH__ = self.fetch ? self.fetch.bind(self) : null;",
      "self.fetch = function(input, init) {",
      "  if (__PRELOADED_WASM__) {",
      "    var handoffBuf = __PRELOADED_WASM__;",
      "    __PRELOADED_WASM__ = null;",
      "    return Promise.resolve(new Response(handoffBuf, {",
      "      status: 200,",
      "      statusText: 'OK',",
      "      headers: { 'Content-Type': 'application/wasm' }",
      "    }));",
      "  }",
      "  return __ORIG_FETCH__ ? __ORIG_FETCH__(input, init) : Promise.reject('no fetch');",
      "};",
      "self.onmessage = function(ev) {",
      "  if (ev.data && ev.data.__duck_wasm__) {",
      "    __PRELOADED_WASM__ = ev.data.__duck_wasm__;",
      "    try {",
      "      self.onmessage = null;",
      "      __BOOT_STOCKFISH__();",
      "      for (var i = 0; i < __EARLY_MSGS__.length; i++) {",
      "        if (typeof self.onmessage === 'function') self.onmessage({ data: __EARLY_MSGS__[i] });",
      "      }",
      "      __EARLY_MSGS__ = [];",
      "    } catch (bootErr) {",
      "      self.postMessage('__duck_wasm_rejected__:' + String(bootErr));",
      "    }",
      "  } else {",
      "    __EARLY_MSGS__.push(ev.data);",
      "  }",
      "};",
      "function __BOOT_STOCKFISH__() {\n"
    ].join("\n");
    return prelude + wasmJsText + "\n}\n";
  }

  function flushQueuedCommandsToWorker() {
    if (!worker || terminated) return;
    for (var i = 0; i < pendingCmds.length; i++) {
      if (!pendingCmds[i].sent) {
        worker.postMessage(pendingCmds[i].cmd);
        pendingCmds[i].sent = true;
      }
    }
  }

  function handleWorkerMessage(ev) {
    if (terminated) return;
    var raw = typeof ev.data === "string" ? ev.data : String(ev.data || "");
    if (raw.indexOf("__duck_wasm_rejected__:") === 0) {
      switchToJsFallback(raw.slice("__duck_wasm_rejected__:".length));
      return;
    }
    var lines = raw.indexOf("\n") !== -1 ? raw.split(/\r?\n/) : [raw];
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      if (!line) continue;
      if (!gotAnyUci) {
        gotAnyUci = true;
        clearWasmFallbackTimer();
        revokeBlobSafe();
        emitTier(usingJsFallback ? "asm-js" : "sf19-nnue");
        pendingCmds.length = 0;
      }
      emitLine(line);
    }
  }

  function attachWorkerHandlers(w) {
    w.onmessage = handleWorkerMessage;
    w.onerror = function(err) {
      if (terminated) return;
      if (switchToJsFallback(err && err.message ? err.message : "wasm worker error")) {
        if (err && typeof err.preventDefault === "function") err.preventDefault();
        return;
      }
      emitError(err && err.message ? err.message : "worker error");
    };
    w.onmessageerror = function() {
      if (terminated) return;
      if (!switchToJsFallback("worker message error")) {
        emitError("worker message error");
      }
    };
  }

  function switchToJsFallback(reason) {
    if (terminated || usingJsFallback || gotAnyUci) return false;
    usingJsFallback = true;
    clearWasmFallbackTimer();
    if (worker) {
      try {
        worker.terminate();
      } catch (err) {
        lastBridgeIssue = err;
      }
      worker = null;
    }
    revokeBlobSafe();

    for (var i = 0; i < pendingCmds.length; i++) {
      pendingCmds[i].sent = false;
    }

    fetch("/stockfish.js")
      .then(function(res) {
        if (!res.ok) throw new Error("stockfish.js HTTP " + res.status);
        return res.text();
      })
      .then(function(jsText) {
        if (terminated) return;
        var blob = new Blob([jsText], { type: "application/javascript" });
        workerBlobUrl = URL.createObjectURL(blob);
        worker = new Worker(workerBlobUrl);
        attachWorkerHandlers(worker);
        flushQueuedCommandsToWorker();
      })
      .catch(function(err) {
        if (terminated) return;
        try {
          worker = new Worker("/stockfish.js");
          attachWorkerHandlers(worker);
          flushQueuedCommandsToWorker();
        } catch (e2) {
          emitError(reason || (err && err.message ? err.message : String(e2)));
        }
      });
    return true;
  }

  function bootPreloadedStockfish19Nnue() {
    var hasWasm =
      typeof WebAssembly === "object" &&
      typeof WebAssembly.instantiate === "function" &&
      typeof Blob === "function" &&
      typeof URL !== "undefined" &&
      typeof URL.createObjectURL === "function" &&
      typeof fetch === "function";

    if (!hasWasm) {
      switchToJsFallback("WebAssembly unavailable");
      emitBooted();
      return;
    }

    Promise.all([fetch("/stockfish.wasm.js"), fetch("/stockfish.wasm")])
      .then(function(resps) {
        if (!resps[0].ok || !resps[1].ok) {
          throw new Error("WASM asset fetch failed: " + resps[0].status + "/" + resps[1].status);
        }
        return Promise.all([resps[0].text(), resps[1].arrayBuffer()]);
      })
      .then(function(payloads) {
        if (terminated) return;
        var jsText = payloads[0];
        var cappedWasmBuf = capWasmMemoryBounds(payloads[1], 1024, 2048); // 64 MB init, 128 MB max
        var wrappedWorkerJs = buildPreloadedWasmWorkerCode(jsText);
        var blob = new Blob([wrappedWorkerJs], { type: "application/javascript" });
        workerBlobUrl = URL.createObjectURL(blob);
        worker = new Worker(workerBlobUrl);
        attachWorkerHandlers(worker);
        worker.postMessage({ __duck_wasm__: cappedWasmBuf }, [cappedWasmBuf]);
        emitTier("sf19-nnue");
        emitBooted();
        flushQueuedCommandsToWorker();
      })
      .catch(function(err) {
        if (terminated) return;
        switchToJsFallback(err && err.message ? err.message : "sf19 wasm preload error");
        emitBooted();
      });
  }

  window.addEventListener("unhandledrejection", function(ev) {
    if (terminated) return;
    var msg = ev && ev.reason ? (ev.reason.message || String(ev.reason)) : "unhandledrejection";
    if (!gotAnyUci && switchToJsFallback(msg)) {
      if (ev && typeof ev.preventDefault === "function") ev.preventDefault();
      return;
    }
    if (!gotAnyUci) {
      emitError(msg);
    }
  });

  window.__terminateEngine = function() {
    terminated = true;
    clearWasmFallbackTimer();
    pendingCmds.length = 0;
    if (worker) {
      try {
        worker.terminate();
      } catch (err) {
        lastBridgeIssue = err;
      }
      worker = null;
    }
    revokeBlobSafe();
    return lastBridgeIssue === null;
  };

  window.sendUci = function(cmd) {
    if (terminated || typeof cmd !== "string" || cmd.length === 0 || cmd.length > 256) return;
    var sentNow = false;
    if (worker) {
      worker.postMessage(cmd);
      sentNow = true;
    }
    if (!gotAnyUci) {
      if (pendingCmds.length < 48) {
        pendingCmds.push({ cmd: cmd, sent: sentNow });
      }
      if (!usingJsFallback && wasmFallbackTimer === null) {
        wasmFallbackTimer = setTimeout(function() {
          wasmFallbackTimer = null;
          if (!terminated && !gotAnyUci && !usingJsFallback) {
            switchToJsFallback("sf19 wasm uci startup timeout");
          }
        }, 3200);
      }
    }
  };

  bootPreloadedStockfish19Nnue();
})();
