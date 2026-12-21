'use strict';
// Shared ad-block constants for the renderer (main.js keeps its own copy for
// the network layer; webview-preload.js handles the DOM layer).
window.KinoAdBlock = {
  domains: ['popads','popcash','adsterra','propellerads','exoclick','clickadu','hilltopads','juicyads','mgid','tsyndicate','acscdn','onclkds','monetag','trafficjunky','doubleclick','googlesyndication','adserver','vast','banner'],
  cleanHosts: ['youtube.com', 'google.com', 'facebook.com', 'x.com', 'github.com'],
  bannerWords: /(banner|advert|promo|sponsor|popup|doubleclick|exoclick|preview|short_ad|vast|vpaid|\.gif(\?|$))/i,
  isAdUrl(url) {
    const re = new RegExp('(^|[./_-])(' + this.domains.join('|') + ')([./_-]|$)', 'i');
    return re.test(url || '');
  },
  isCleanHost(url) {
    try {
      const h = new URL(url).hostname.replace(/^www\./, '');
      return this.cleanHosts.some((c) => h === c || h.endsWith('.' + c));
    } catch (_) { return false; }
  },
};
