// スキップ補助層。旧ねこぶらうざの clickSkipButton を再利用し、
// 対象は主video（html5-main-video）に限定する。保険として発動回数を数える。
(function () {
  'use strict';
  if (window.__totoSkipInstalled) return;
  window.__totoSkipInstalled = true;
  window.__totoSkipActivations = 0;
  var mutedByUs = false;

  function assist() {
    var skipBtn = document.querySelector(
      '.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern, ' +
      '.ytp-ad-skip-button-container button');
    if (skipBtn) {
      skipBtn.click();
      window.__totoSkipActivations++;
    }
    var player = document.querySelector('.html5-video-player');
    var video = document.querySelector('video.html5-main-video');
    if (!player || !video) return;
    var isAd = player.classList.contains('ad-showing') ||
      player.classList.contains('ad-interrupting');
    if (isAd) {
      if (!video.muted) { video.muted = true; mutedByUs = true; }
      if (isFinite(video.duration) && video.duration > 0 &&
          video.currentTime < video.duration - 0.3) {
        try { video.currentTime = video.duration - 0.1; } catch (e) {}
        window.__totoSkipActivations++;
      }
    } else if (mutedByUs) {
      video.muted = false;
      mutedByUs = false;
    }
  }

  setInterval(assist, 500);
})();
