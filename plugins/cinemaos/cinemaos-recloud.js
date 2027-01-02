/**
 * CinemaOS - ReCloud anime (Nuvio QuickJS plugin).
 *  id (kitsu:/anilist:/mal:/TMDB via arm.haglund.dev) -> AniList id -> player page -> its sources address
 *  -> 1080p HLS, sub and dub, often with several audio tracks. Exact id, no title search.
 * Its links have no file name, so "&f=.m3u8" is added: the server ignores it and the players see a playlist.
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
var NAME = 'ReCloud', QUALITY = '1080p';
var SITE = 'https://cdn.4animo.xyz';
var PLAY_HEADERS = { 'User-Agent': UA, Origin: SITE, Referer: SITE + '/' };
async function getText(url, headers) {
  var res = await fetch(url, { headers: headers });
  if (!res.ok) throw new Error('HTTP ' + res.status);
  return await res.text();
}

/** base64 / base64url -> bytes -> XOR with key(i) -> UTF-8 text */
function unmask(b64, key) {
  var s = String(b64).replace(/-/g, '+').replace(/_/g, '/');
  while (s.length % 4) s += '=';
  var raw = atob(s), out = [];
  for (var i = 0; i < raw.length; i++) out.push(String.fromCharCode((raw.charCodeAt(i) & 255) ^ key(i)));
  var bytes = out.join('');
  try { return decodeURIComponent(escape(bytes)); } catch (e) { return bytes; }
}

/** Absolute address of a site path. */
function absolute(path) {
  var p = String(path || '');
  return /^https?:/.test(p) ? p : p.charAt(0) === '/' ? SITE + p : '';
}

function subtitleList(tracks) {
  var subs = [];
  (Array.isArray(tracks) ? tracks : []).forEach(function (t) {
    var url = absolute(t && (t.file || t.src || t.url));
    var label = String((t && (t.label || t.lang)) || 'Subtitle');
    if (!url || /thumb|chapter|preview/i.test(String(t.kind || '') + label)) return;
    subs.push({ id: NAME + '-' + subs.length, url: url, lang: /english/i.test(label) ? 'en' : String(t.lang || 'und'), label: label, headers: PLAY_HEADERS });
  });
  return subs;
}
async function sourceFor(anilist, episode, audio) {
  var page = SITE + '/embed/ani/' + anilist + '/' + episode + '/' + audio + '?k=1';
  var m = (await getText(page, { 'User-Agent': UA, Referer: 'https://google.com/' })).match(/sourcesUrl\s*=\s*['"]([^'"]+)/);
  if (!m) return null;
  var d = await getJson(absolute(m[1].replace(/\\\//g, '/')), { 'User-Agent': UA, Accept: 'application/json', Referer: page });
  var url = absolute(d && d.sources && d.sources[0] && d.sources[0].file);
  if (!url) return null;
  if (!/\.m3u8/.test(url)) url += (url.indexOf('?') < 0 ? '?' : '&') + 'f=.m3u8';
  return { url: url, subtitles: subtitleList(d.tracks) };
}
/** SUB and DUB for each matching AniList entry; the first entry with a link wins. */
async function getStreams(tmdbId, mediaType, season, episode) {
  try {
    var targets = await resolveTargets(tmdbId, mediaType, season, episode);
    for (var i = 0; i < targets.length; i++) {
      var found = await Promise.all(['sub', 'dub'].map(function (audio) {
        return sourceFor(targets[i].anilist, targets[i].episode, audio).catch(function () { return null; });
      }));
      var out = [];
      found.forEach(function (r, k) {
        // A title with one audio can answer both asks with the same file.
        if (!r || (out.length && out[0].url === r.url)) return;
        var tag = k ? 'DUB' : 'SUB';
        out.push({
          name: NAME + ' \u00b7 ' + tag,
          title: NAME + ' \u00b7 ' + tag + ' \u00b7 HLS',
          url: r.url,
          quality: QUALITY,
          language: k ? 'English' : 'Japanese',
          provider: NAME,
          type: 'hls',
          headers: PLAY_HEADERS,
          subtitles: r.subtitles
        });
      });
      if (out.length) return out;
    }
    return [];
  } catch (e) {
    console.log('[' + NAME + '] ' + (e && e.message ? e.message : e));
    return [];
  }
}

module.exports = { getStreams: getStreams };
