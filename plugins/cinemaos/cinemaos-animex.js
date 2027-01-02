/**
 * CinemaOS - AnimeX anime (Nuvio QuickJS plugin).
 *  id (kitsu:/anilist:/mal:/TMDB via arm.haglund.dev) -> AniList id -> AnimeX GraphQL (the site's own id)
 *  -> rest/api/sources for its default server, sub and dub -> 1080p HLS. Exact id lookup, no title search.
 * The same service answers on anidap.lol and animex.one. Some networks cut connections to animex.one, so it is second.
 * Its other servers answer with encrypted links and are not used. Host notes: no timers.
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
var SITE = 'https://animex.one';
var HOSTS = [
  { site: 'https://anidap.lol', graphql: 'https://graphql.anidap.lol/graphql', rest: 'https://chad.anidap.lol/rest/api' },
  { site: SITE, graphql: 'https://graphql.animex.one/graphql', rest: 'https://pp.animex.one/rest/api' }
];
var PLAY_HEADERS = { 'User-Agent': UA, Origin: SITE, Referer: SITE + '/' };
var SERVER = 'nero';

/** Asks each host in turn; a dropped connection or an HTTP error moves on to the next. */
async function ask(build) {
  for (var i = 0; i < HOSTS.length; i++) {
    try {
      var r = build(HOSTS[i]);
      var headers = { 'User-Agent': UA, Accept: 'application/json', Origin: HOSTS[i].site, Referer: HOSTS[i].site + '/' };
      if (r.body) headers['Content-Type'] = 'application/json';
      var res = await fetch(r.url, { method: r.body ? 'POST' : 'GET', headers: headers, body: r.body });
      if (res.ok) return await res.json();
    } catch (e) {}
  }
  return null;
}

async function siteId(anilist) {
  var body = JSON.stringify({ query: 'query($a:Int){anime(anilistId:$a){id}}', variables: { a: anilist } });
  var j = await ask(function (h) { return { url: h.graphql, body: body }; });
  return (j && j.data && j.data.anime && j.data.anime.id) || null;
}

async function sourceFor(id, episode, audio) {
  var path = '/sources?id=' + encodeURIComponent(id) + '&epNum=' + episode + '&type=' + audio + '&providerId=' + SERVER;
  var j = await ask(function (h) { return { url: h.rest + path }; });
  var s = ((j && j.sources) || []).find(function (x) { return x && /^https?:/.test(String(x.url)); });
  if (!s) return null;
  var subs = [];
  (Array.isArray(j.tracks) ? j.tracks : []).forEach(function (t) {
    var label = String((t && (t.label || t.lang)) || 'Subtitle');
    if (!t || !/^https?:/.test(String(t.url)) || /thumb|chapter/i.test(label + t.url)) return;
    subs.push({ id: 'animex-' + audio + '-' + subs.length, url: t.url, lang: /english/i.test(label) ? 'en' : String(t.lang || 'und'), label: label, headers: PLAY_HEADERS });
  });
  return { url: s.url, subtitles: subs, audio: audio };
}

async function getStreams(tmdbId, mediaType, season, episode) {
  try {
    var targets = await resolveTargets(tmdbId, mediaType, season, episode);
    for (var i = 0; i < targets.length; i++) {
      var id = null;
      try { id = await siteId(targets[i].anilist); } catch (e) {}
      if (!id) continue;
      var out = [], audios = ['sub', 'dub'];
      for (var k = 0; k < audios.length; k++) {
        var r = null;
        try { r = await sourceFor(id, targets[i].episode, audios[k]); } catch (e) {}
        // A title with one audio can answer both asks with the same file.
        if (!r || (out.length && out[0].url === r.url)) continue;
        var tag = r.audio.toUpperCase();
        out.push({
          name: 'AnimeX \u00b7 ' + tag,
          title: 'AnimeX \u00b7 ' + tag + ' \u00b7 HLS',
          url: r.url,
          quality: 'Auto',
          language: r.audio === 'dub' ? 'English' : 'Japanese',
          provider: 'AnimeX',
          type: 'hls',
          headers: PLAY_HEADERS,
          subtitles: r.subtitles
        });
      }
      if (out.length) return out;
    }
    return [];
  } catch (e) {
    console.log('[cinemaos-animex] ' + (e && e.message ? e.message : e));
    return [];
  }
}

module.exports = { getStreams: getStreams };
