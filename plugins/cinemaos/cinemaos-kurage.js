/**
 * CinemaOS - Kurage anime (Nuvio QuickJS plugin).
 *  id (kitsu:/anilist:/mal:/TMDB via arm.haglund.dev) -> AniList id -> kurage.live tRPC episodes.source (sub + dub)
 *  -> direct MP4 through the site's own proxy. Exact id lookup, no title search. Host notes: no timers.
 */
var ARM = 'https://arm.haglund.dev/api/v2';
var UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36';

async function getJson(url, headers) {
  var res = await fetch(url, { headers: headers || { Accept: 'application/json' } });
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + url);
  return await res.json();
}

/** -> [{ anilist, episode }] candidates, best first. Empty when the id cannot be mapped. */
async function resolveTargets(tmdbId, mediaType, season, episode) {
  var id = String(tmdbId || '').trim();
  var ep = Number(episode) || 1;
  var m = id.match(/^(kitsu|anilist|mal|myanimelist):(\d+)/i);
  if (m) {
    var src = m[1].toLowerCase() === 'mal' ? 'myanimelist' : m[1].toLowerCase();
    if (src === 'anilist') return [{ anilist: Number(m[2]), episode: ep }];
    var r = await getJson(ARM + '/ids?source=' + src + '&id=' + m[2]);
    return r && r.anilist ? [{ anilist: r.anilist, episode: ep }] : [];
  }
  if (!/^\d+$/.test(id)) return [];
  var list;
  // arm's CDN keeps a wrong error page for some ids for two weeks; a changed address gets a fresh answer.
  try { list = await getJson(ARM + '/themoviedb?id=' + id).catch(function () { return getJson(ARM + '/themoviedb?id=' + id + '&retry=1'); }); } catch (e) { return []; }
  if (!Array.isArray(list)) return [];
  list = list.filter(function (e) { return e && e.anilist; }).sort(function (a, b) { return a.anilist - b.anilist; });
  if (mediaType === 'movie') {
    return list.filter(function (e) { return e.media === 'MOVIE'; }).map(function (e) { return { anilist: e.anilist, episode: 1 }; });
  }
  var s = Number(season) || 1;
  var tv = list.filter(function (e) { return e.media === 'TV' || e.media === 'ONA'; });
  var hits = tv.filter(function (e) { return e['themoviedb-season'] === s || (e['themoviedb-season'] == null && s === 1); });
  // ARM often files every cour of a show under TMDB season 1 (The Apothecary Diaries). With no entry for this
  // season, the s-th TV entry (oldest first) stands for it.
  if (!hits.length && s > 1 && tv.length >= s) hits = [tv[s - 1]];
  return hits.map(function (e) { return { anilist: e.anilist, episode: ep }; });
}
var SITE = 'https://kurage.live';
var HEADERS = { 'User-Agent': UA, Accept: 'application/json', Origin: SITE, Referer: SITE + '/' };
var PLAY_HEADERS = { 'User-Agent': UA, Origin: SITE, Referer: SITE + '/' };

/** -> [{ url, label, type, audio }] for one episode, sub first. */
async function sourcesFor(t) {
  var langs = ['sub', 'dub'];
  var input = {};
  langs.forEach(function (l, i) { input[i] = { json: { animeId: t.anilist, episode: t.episode, language: l } }; });
  var res = await fetch(SITE + '/api/trpc/episodes.source,episodes.source?batch=1&input=' + encodeURIComponent(JSON.stringify(input)), { headers: HEADERS });
  // One language missing makes the whole batch answer 207, with an error entry in its place.
  var list = await res.json();
  if (!Array.isArray(list)) return [];
  var out = [], seen = {};
  list.forEach(function (entry, i) {
    var json = entry && entry.result && entry.result.data && entry.result.data.json;
    ((json && json.servers) || []).forEach(function (s) {
      var url = String((s && s.url) || '');
      if (url.charAt(0) === '/') url = SITE + url;
      if (!/^https?:/.test(url) || seen[url]) return;
      seen[url] = 1;
      var hls = /hls|m3u8/i.test(String(s.sourceType)) || /\.m3u8/.test(url);
      out.push({ url: url, label: String(s.label || 'Server'), type: hls ? 'hls' : 'mp4', audio: langs[i] });
    });
  });
  return out;
}

async function getStreams(tmdbId, mediaType, season, episode) {
  try {
    var targets = await resolveTargets(tmdbId, mediaType, season, episode);
    for (var i = 0; i < targets.length; i++) {
      var found = [];
      try { found = await sourcesFor(targets[i]); } catch (e) {}
      if (!found.length) continue;
      return found.map(function (s) {
        var q = (s.label.match(/(\d{3,4})p/i) || [])[1];
        var quality = q ? q + 'p' : 'Auto';
        return {
          name: 'Kurage \u00b7 ' + s.audio.toUpperCase() + ' \u00b7 ' + quality,
          title: 'Kurage \u00b7 ' + s.label,
          url: s.url,
          quality: quality,
          language: s.audio === 'dub' ? 'English' : 'Japanese',
          provider: 'Kurage',
          type: s.type,
          headers: PLAY_HEADERS
        };
      });
    }
    return [];
  } catch (e) {
    console.log('[cinemaos-kurage] ' + (e && e.message ? e.message : e));
    return [];
  }
}

module.exports = { getStreams: getStreams };
