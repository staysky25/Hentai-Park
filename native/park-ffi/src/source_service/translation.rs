use super::*;
use regex::Regex;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::sync::{OnceLock, Weak};
use std::time::Instant;
use tokio::sync::Mutex;

type TranslationKey = (String, String);

const TRANSLATE_USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

#[derive(Clone)]
pub(super) struct BingAuth {
    host: String,
    ig: String,
    iid: String,
    key: String,
    token: String,
    expires_at: Instant,
}

#[derive(Default)]
pub(super) struct TranslationState {
    ready: VecDeque<(TranslationKey, String)>,
    pending: HashMap<TranslationKey, Weak<Mutex<()>>>,
    google_limited_until: Option<Instant>,
    bing_limited_until: Option<Instant>,
    bing_auth: Option<BingAuth>,
}

enum ProviderError {
    Cancelled,
    RateLimited,
    Unavailable,
}

impl From<ProviderError> for SourceFailure {
    fn from(value: ProviderError) -> Self {
        match value {
            ProviderError::Cancelled => SourceFailure::Cancelled,
            ProviderError::RateLimited => SourceFailure::Limit,
            ProviderError::Unavailable => SourceFailure::Unavailable,
        }
    }
}

impl TranslationState {
    fn lookup(&mut self, key: &TranslationKey) -> Result<Option<String>> {
        if let Some(index) = self.ready.iter().position(|(cached, _)| cached == key) {
            let entry = self.ready.remove(index).unwrap();
            let text = entry.1.clone();
            self.ready.push_back(entry);
            return Ok(Some(text));
        }
        let now = Instant::now();
        let google_blocked = self.google_limited_until.is_some_and(|d| d > now);
        let bing_blocked = self.bing_limited_until.is_some_and(|d| d > now);
        if google_blocked && bing_blocked {
            return Err(SourceFailure::Limit);
        }
        Ok(None)
    }

    fn gate(&mut self, key: &TranslationKey) -> Arc<Mutex<()>> {
        self.pending.retain(|_, gate| gate.strong_count() > 0);
        if let Some(gate) = self.pending.get(key).and_then(Weak::upgrade) {
            return gate;
        }
        let gate = Arc::new(Mutex::new(()));
        self.pending.insert(key.clone(), Arc::downgrade(&gate));
        gate
    }
}

fn bing_target_code(target: &str) -> &str {
    match target {
        "zh-CN" => "zh-Hans",
        "zh-TW" => "zh-Hant",
        other => other,
    }
}

fn parse_retry_after_secs(
    response: &park_net::Response,
    min: u64,
    max: u64,
    default: u64,
) -> u64 {
    response
        .headers
        .get("retry-after")
        .and_then(|header| header.to_str().ok())
        .and_then(|text| text.trim().parse::<u64>().ok())
        .unwrap_or(default)
        .clamp(min, max)
}

fn extract_bing_auth(host: &str, html: &str) -> Option<BingAuth> {
    static RE_IG: OnceLock<Regex> = OnceLock::new();
    static RE_IID: OnceLock<Regex> = OnceLock::new();
    static RE_PARAMS: OnceLock<Regex> = OnceLock::new();

    let ig_re = RE_IG.get_or_init(|| Regex::new(r#"IG:"([^"]+)""#).unwrap());
    let iid_re = RE_IID.get_or_init(|| Regex::new(r#"data-iid="([^"]+)""#).unwrap());
    let params_re = RE_PARAMS.get_or_init(|| {
        Regex::new(r#"params_AbusePreventionHelper\s*=\s*\[(\d+),"([^"]+)",(\d+)\]"#).unwrap()
    });

    let ig = ig_re.captures(html)?.get(1)?.as_str().to_owned();
    let iid = iid_re
        .captures(html)
        .and_then(|c| c.get(1))
        .map(|m| m.as_str().to_owned())
        .unwrap_or_else(|| "translator.5024".to_owned());
    let params = params_re.captures(html)?;
    let key = params.get(1)?.as_str().to_owned();
    let token = params.get(2)?.as_str().to_owned();
    let raw_ttl = params.get(3)?.as_str().parse::<u64>().unwrap_or(3600);
    let ttl_secs = raw_ttl.clamp(60, 1800);

    Some(BingAuth {
        host: host.to_owned(),
        ig,
        iid,
        key,
        token,
        expires_at: Instant::now() + Duration::from_secs(ttl_secs),
    })
}

impl SourceService {
    fn lock_translations(&self) -> Result<std::sync::MutexGuard<'_, TranslationState>> {
        self.translations
            .lock()
            .map_err(|_| SourceFailure::Unavailable)
    }

    fn translation_session(&self) -> Result<park_net::Session> {
        self.routes
            .sessions
            .partition("_translation", Purpose::Translation)
            .map_err(|_| SourceFailure::Storage)
    }

    fn try_google_translate(
        &self,
        session: &park_net::Session,
        text: &str,
        target: &str,
        request: &Request,
    ) -> std::result::Result<String, ProviderError> {
        {
            let Ok(cache) = self.translations.lock() else {
                return Err(ProviderError::Unavailable);
            };
            if cache
                .google_limited_until
                .is_some_and(|deadline| deadline > Instant::now())
            {
                return Err(ProviderError::RateLimited);
            }
        }

        let host = "translate.googleapis.com";
        let mut url = Url::parse("https://translate.googleapis.com/translate_a/single").unwrap();
        url.query_pairs_mut().extend_pairs([
            ("client", "gtx"),
            ("sl", "auto"),
            ("tl", target),
            ("dt", "t"),
            ("q", text),
        ]);
        let mut req = park_net::Request {
            url,
            method: "GET".parse().unwrap(),
            headers: Default::default(),
            body: None,
            connect_address: None,
            follow_redirects: false,
        };
        req.headers
            .insert("user-agent", TRANSLATE_USER_AGENT.parse().unwrap());
        let response = self
            .routes
            .runtime
            .block_on(self.routes.transport.execute(
                session,
                &[host.to_owned()],
                req,
                512_000,
                Duration::from_secs(12),
                &request.cancelled,
            ))
            .map_err(|err| match err {
                park_net::Error::Cancelled => ProviderError::Cancelled,
                _ => ProviderError::Unavailable,
            })?;
        if response.status.as_u16() == 429 {
            let wait = parse_retry_after_secs(&response, 60, 1800, 300);
            if let Ok(mut cache) = self.translations.lock() {
                let deadline = Instant::now() + Duration::from_secs(wait);
                cache.google_limited_until = Some(
                    cache
                        .google_limited_until
                        .map_or(deadline, |old| old.max(deadline)),
                );
            }
            return Err(ProviderError::RateLimited);
        }
        if !response.status.is_success() {
            return Err(ProviderError::Unavailable);
        }
        let body: Value =
            serde_json::from_slice(&response.body).map_err(|_| ProviderError::Unavailable)?;
        let sections = body[0].as_array().ok_or(ProviderError::Unavailable)?;
        let mut translated = String::new();
        for section in sections {
            // The service can append metadata-only rows to a sentence list.
            if let Some(part) = section[0].as_str() {
                translated.push_str(part);
            }
        }
        let translated = translated.trim();
        if translated.is_empty() {
            return Err(ProviderError::Unavailable);
        }
        Ok(translated.to_owned())
    }

    fn fetch_bing_auth(
        &self,
        session: &park_net::Session,
        request: &Request,
    ) -> std::result::Result<BingAuth, ProviderError> {
        let mut req = park_net::Request {
            url: Url::parse("https://www.bing.com/translator").unwrap(),
            method: "GET".parse().unwrap(),
            headers: Default::default(),
            body: None,
            connect_address: None,
            follow_redirects: true,
        };
        req.headers
            .insert("user-agent", TRANSLATE_USER_AGENT.parse().unwrap());
        let response = self
            .routes
            .runtime
            .block_on(self.routes.transport.execute(
                session,
                &["www.bing.com".to_owned(), "cn.bing.com".to_owned()],
                req,
                2 * 1024 * 1024,
                Duration::from_secs(12),
                &request.cancelled,
            ))
            .map_err(|err| match err {
                park_net::Error::Cancelled => ProviderError::Cancelled,
                _ => ProviderError::Unavailable,
            })?;
        if response.status.as_u16() == 429 {
            return Err(ProviderError::RateLimited);
        }
        if !response.status.is_success() {
            return Err(ProviderError::Unavailable);
        }
        let host = response
            .url
            .host_str()
            .filter(|h| *h == "www.bing.com" || *h == "cn.bing.com")
            .unwrap_or("www.bing.com")
            .to_owned();
        let html = std::str::from_utf8(&response.body).map_err(|_| ProviderError::Unavailable)?;
        let auth = extract_bing_auth(&host, html).ok_or(ProviderError::Unavailable)?;
        if let Ok(mut cache) = self.translations.lock() {
            cache.bing_auth = Some(auth.clone());
        }
        Ok(auth)
    }

    fn execute_bing_translate(
        &self,
        session: &park_net::Session,
        auth: &BingAuth,
        text: &str,
        target: &str,
        request: &Request,
    ) -> std::result::Result<String, ProviderError> {
        let mut post_url = Url::parse(&format!("https://{}/ttranslatev3", auth.host))
            .map_err(|_| ProviderError::Unavailable)?;
        post_url.query_pairs_mut().extend_pairs([
            ("isVertical", "1"),
            ("IG", auth.ig.as_str()),
            ("IID", &format!("{}.1", auth.iid)),
        ]);
        let form = url::form_urlencoded::Serializer::new(String::new())
            .append_pair("fromLang", "auto-detect")
            .append_pair("text", text)
            .append_pair("to", bing_target_code(target))
            .append_pair("token", &auth.token)
            .append_pair("key", &auth.key)
            .finish();

        let mut req = park_net::Request {
            url: post_url,
            method: "POST".parse().unwrap(),
            headers: Default::default(),
            body: Some(form.into_bytes().into()),
            connect_address: None,
            follow_redirects: true,
        };
        req.headers
            .insert("user-agent", TRANSLATE_USER_AGENT.parse().unwrap());
        req.headers.insert(
            "content-type",
            "application/x-www-form-urlencoded".parse().unwrap(),
        );
        req.headers.insert(
            "referer",
            format!("https://{}/translator", auth.host)
                .parse()
                .map_err(|_| ProviderError::Unavailable)?,
        );
        req.headers.insert(
            "origin",
            format!("https://{}", auth.host)
                .parse()
                .map_err(|_| ProviderError::Unavailable)?,
        );

        let response = self
            .routes
            .runtime
            .block_on(self.routes.transport.execute(
                session,
                &["www.bing.com".to_owned(), "cn.bing.com".to_owned()],
                req,
                512_000,
                Duration::from_secs(12),
                &request.cancelled,
            ))
            .map_err(|err| match err {
                park_net::Error::Cancelled => ProviderError::Cancelled,
                _ => ProviderError::Unavailable,
            })?;

        if response.status.as_u16() == 429 {
            let wait = parse_retry_after_secs(&response, 30, 1800, 120);
            if let Ok(mut cache) = self.translations.lock() {
                let deadline = Instant::now() + Duration::from_secs(wait);
                cache.bing_limited_until = Some(
                    cache
                        .bing_limited_until
                        .map_or(deadline, |old| old.max(deadline)),
                );
            }
            return Err(ProviderError::RateLimited);
        }
        if !response.status.is_success() {
            return Err(ProviderError::Unavailable);
        }
        let body: Value =
            serde_json::from_slice(&response.body).map_err(|_| ProviderError::Unavailable)?;
        let translated = body
            .as_array()
            .and_then(|arr| arr.first())
            .and_then(|item| item.get("translations"))
            .and_then(|t| t.as_array())
            .and_then(|arr| arr.first())
            .and_then(|item| item.get("text"))
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or(ProviderError::Unavailable)?;
        Ok(translated.to_owned())
    }

    fn try_bing_translate(
        &self,
        session: &park_net::Session,
        text: &str,
        target: &str,
        request: &Request,
    ) -> std::result::Result<String, ProviderError> {
        let cached_auth = {
            let Ok(cache) = self.translations.lock() else {
                return Err(ProviderError::Unavailable);
            };
            if cache
                .bing_limited_until
                .is_some_and(|deadline| deadline > Instant::now())
            {
                return Err(ProviderError::RateLimited);
            }
            cache
                .bing_auth
                .as_ref()
                .filter(|auth| auth.expires_at > Instant::now())
                .cloned()
        };

        let used_cached = cached_auth.is_some();
        let auth = match cached_auth {
            Some(existing) => existing,
            None => self.fetch_bing_auth(session, request)?,
        };

        match self.execute_bing_translate(session, &auth, text, target, request) {
            Ok(text) => Ok(text),
            Err(ProviderError::Unavailable) if used_cached => {
                if let Ok(mut cache) = self.translations.lock() {
                    cache.bing_auth = None;
                }
                let fresh = self.fetch_bing_auth(session, request)?;
                self.execute_bing_translate(session, &fresh, text, target, request)
            }
            Err(err) => Err(err),
        }
    }
}

#[uniffi::export]
impl SourceService {
    pub fn translate_text(
        &self,
        text: String,
        target: String,
        request: Arc<Request>,
    ) -> Result<String> {
        if text.trim().is_empty()
            || text.encode_utf16().count() > 1000
            || !park_domain::settings::valid("translateTargets", &json!([target]))
        {
            return Err(SourceFailure::Unsupported);
        }
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        let key = (target, text);
        let gate = {
            let mut cache = self.lock_translations()?;
            if let Some(hit) = cache.lookup(&key)? {
                return Ok(hit);
            }
            cache.gate(&key)
        };
        // The next caller can take over immediately if the one doing the network read is cancelled.
        let _leader = self.routes.runtime.block_on(async {
            tokio::select! {
                biased;
                _ = request.cancelled.cancelled() => Err(SourceFailure::Cancelled),
                guard = gate.lock() => Ok(guard),
            }
        })?;
        if let Some(hit) = self.lock_translations()?.lookup(&key)? {
            return Ok(hit);
        }
        let (target, text) = &key;
        let session = self.translation_session()?;

        let translated = match self.try_google_translate(&session, text, target, &request) {
            Ok(result) => result,
            Err(ProviderError::Cancelled) => return Err(SourceFailure::Cancelled),
            Err(google_err) => match self.try_bing_translate(&session, text, target, &request) {
                Ok(result) => result,
                Err(ProviderError::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(bing_err) => {
                    if matches!(google_err, ProviderError::RateLimited)
                        || matches!(bing_err, ProviderError::RateLimited)
                    {
                        return Err(SourceFailure::Limit);
                    }
                    return Err(SourceFailure::Unavailable);
                }
            },
        };

        if translated.len() <= 16_384 {
            let mut cache = self.lock_translations()?;
            cache.ready.push_back((key, translated.to_owned()));
            if cache.ready.len() > 512 {
                cache.ready.pop_front();
            }
        }
        Ok(translated)
    }
}
