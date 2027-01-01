//! Криптографія PQ-OMEMO2 для jabberx.core.PqNative.
//!
//! Функції не мають стану: записи сеансів і ключів приходять у байтах, а змінені повертаються.
//! Зберігає їх Kotlin, в одній транзакції з усім іншим.

use std::time::SystemTime;

use async_trait::async_trait;
use futures_util::FutureExt as _;
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JIntArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jobjectArray};
use libsignal_protocol::kem::{KeyPair as KemPair, KeyType, PublicKey as KemPublic};
use libsignal_protocol::*;
use rand::TryRngCore as _;
use rand::rngs::OsRng;
use zeroize::Zeroizing;

type Bytes = Vec<u8>;
type Secret = Zeroizing<Bytes>;

struct Failure(String);

impl From<SignalProtocolError> for Failure {
    fn from(e: SignalProtocolError) -> Self {
        // Перше слово розбирає Kotlin
        let kind = match e {
            SignalProtocolError::DuplicatedMessage(..) => "duplicate",
            SignalProtocolError::InvalidPreKeyId
            | SignalProtocolError::InvalidSignedPreKeyId
            | SignalProtocolError::InvalidKyberPreKeyId => "missing",
            SignalProtocolError::SessionNotFound(..) => "session",
            _ => "invalid",
        };
        Failure(format!("{kind} {e}"))
    }
}
impl From<jni::errors::Error> for Failure {
    fn from(e: jni::errors::Error) -> Self {
        Failure(format!("invalid {e}"))
    }
}
fn bad(text: &str) -> Failure {
    Failure(format!("invalid {text}"))
}
type Outcome<T> = Result<T, Failure>;

/// Усі сховища нижче відповідають одразу, тож чекати нема на що.
fn now<T>(f: impl Future<Output = T>) -> T {
    f.now_or_never().expect("stores never wait")
}

fn pos(n: jint) -> Outcome<u32> {
    u32::try_from(n).map_err(|_| bad("number"))
}

fn address(name: &str, device: jint) -> Outcome<ProtocolAddress> {
    let device = pos(device).ok().and_then(|d| DeviceId::try_from(d).ok());
    Ok(ProtocolAddress::new(name.to_owned(), device.ok_or_else(|| bad("device"))?))
}

// Сховища на один виклик

struct Identities(IdentityKeyPair);
#[async_trait(?Send)]
impl IdentityKeyStore for Identities {
    async fn get_identity_key_pair(&self) -> Result<IdentityKeyPair, SignalProtocolError> {
        Ok(self.0)
    }
    async fn get_local_registration_id(&self) -> Result<u32, SignalProtocolError> {
        Ok(1)
    }
    async fn save_identity(&mut self, _: &ProtocolAddress, _: &IdentityKey) -> Result<IdentityChange, SignalProtocolError> {
        Ok(IdentityChange::NewOrUnchanged)
    }
    // Довіру перевіряє Kotlin ще до виклику
    async fn is_trusted_identity(&self, _: &ProtocolAddress, _: &IdentityKey, _: Direction) -> Result<bool, SignalProtocolError> {
        Ok(true)
    }
    async fn get_identity(&self, _: &ProtocolAddress) -> Result<Option<IdentityKey>, SignalProtocolError> {
        Ok(None)
    }
}

struct Sessions(Option<SessionRecord>);
impl Sessions {
    fn new(record: Option<Bytes>) -> Outcome<Self> {
        Ok(Sessions(record.map(|r| SessionRecord::deserialize(&r)).transpose()?))
    }
    fn bytes(&self) -> Outcome<Bytes> {
        Ok(self.0.as_ref().ok_or_else(|| bad("no session"))?.serialize()?)
    }
}
#[async_trait(?Send)]
impl SessionStore for Sessions {
    async fn load_session(&self, _: &ProtocolAddress) -> Result<Option<SessionRecord>, SignalProtocolError> {
        Ok(self.0.clone())
    }
    async fn store_session(&mut self, _: &ProtocolAddress, record: &SessionRecord) -> Result<(), SignalProtocolError> {
        self.0 = Some(record.clone());
        Ok(())
    }
}

struct PreKeys(Option<PreKeyRecord>, /* використано */ bool);
#[async_trait(?Send)]
impl PreKeyStore for PreKeys {
    async fn get_pre_key(&self, id: PreKeyId) -> Result<PreKeyRecord, SignalProtocolError> {
        self.0.clone().filter(|k| k.id().is_ok_and(|i| i == id)).ok_or(SignalProtocolError::InvalidPreKeyId)
    }
    async fn save_pre_key(&mut self, _: PreKeyId, _: &PreKeyRecord) -> Result<(), SignalProtocolError> {
        Ok(())
    }
    async fn remove_pre_key(&mut self, _: PreKeyId) -> Result<(), SignalProtocolError> {
        self.1 = true;
        Ok(())
    }
}

struct SignedKeys(Option<SignedPreKeyRecord>);
#[async_trait(?Send)]
impl SignedPreKeyStore for SignedKeys {
    async fn get_signed_pre_key(&self, id: SignedPreKeyId) -> Result<SignedPreKeyRecord, SignalProtocolError> {
        self.0.clone().filter(|k| k.id().is_ok_and(|i| i == id)).ok_or(SignalProtocolError::InvalidSignedPreKeyId)
    }
    async fn save_signed_pre_key(&mut self, _: SignedPreKeyId, _: &SignedPreKeyRecord) -> Result<(), SignalProtocolError> {
        Ok(())
    }
}

struct KemKeys(Option<KyberPreKeyRecord>, bool);
#[async_trait(?Send)]
impl KyberPreKeyStore for KemKeys {
    async fn get_kyber_pre_key(&self, id: KyberPreKeyId) -> Result<KyberPreKeyRecord, SignalProtocolError> {
        self.0.clone().filter(|k| k.id().is_ok_and(|i| i == id)).ok_or(SignalProtocolError::InvalidKyberPreKeyId)
    }
    async fn save_kyber_pre_key(&mut self, _: KyberPreKeyId, _: &KyberPreKeyRecord) -> Result<(), SignalProtocolError> {
        Ok(())
    }
    async fn mark_kyber_pre_key_used(&mut self, _: KyberPreKeyId, _: SignedPreKeyId, _: &PublicKey) -> Result<(), SignalProtocolError> {
        self.1 = true;
        Ok(())
    }
}

// Перетворення для JNI

struct Jni<'a, 'l>(&'a mut JNIEnv<'l>);
impl<'l> Jni<'_, 'l> {
    fn bytes(&mut self, a: &JByteArray) -> Outcome<Bytes> {
        if a.is_null() { return Err(bad("null")); }
        Ok(self.0.convert_byte_array(a)?)
    }
    fn maybe(&mut self, a: &JByteArray) -> Outcome<Option<Bytes>> {
        if a.is_null() { Ok(None) } else { self.bytes(a).map(Some) }
    }
    fn secret(&mut self, a: &JByteArray) -> Outcome<Secret> {
        self.bytes(a).map(Zeroizing::new)
    }
    fn maybe_secret(&mut self, a: &JByteArray) -> Outcome<Option<Secret>> {
        self.maybe(a).map(|o| o.map(Zeroizing::new))
    }
    fn text(&mut self, s: &JString) -> Outcome<String> {
        Ok(self.0.get_string(s)?.into())
    }
    fn ints(&mut self, a: &JIntArray) -> Outcome<Vec<u32>> {
        let mut out = vec![0; self.0.get_array_length(a)? as usize];
        self.0.get_int_array_region(a, 0, &mut out)?;
        out.into_iter().map(|i| u32::try_from(i).map_err(|_| bad("number"))).collect()
    }
    fn all(&mut self, a: &JObjectArray) -> Outcome<Vec<Bytes>> {
        (0..self.0.get_array_length(a)?).map(|i| {
            let item: JByteArray = self.0.get_object_array_element(a, i)?.into();
            let bytes = self.bytes(&item);
            self.0.delete_local_ref(item)?;
            bytes
        }).collect()
    }
    fn texts(&mut self, a: &JObjectArray) -> Outcome<Vec<String>> {
        (0..self.0.get_array_length(a)?).map(|i| {
            let item: JString = self.0.get_object_array_element(a, i)?.into();
            let text = self.text(&item);
            self.0.delete_local_ref(item)?;
            text
        }).collect()
    }
}

/// Помилку й паніку перетворює на виняток Java.
fn run<'l, T>(env: &mut JNIEnv<'l>, none: T, f: impl FnOnce(&mut Jni<'_, 'l>) -> Outcome<T>) -> T {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(&mut Jni(env))));
    let text = match result {
        Ok(Ok(value)) => return value,
        Ok(Err(Failure(text))) => text,
        Err(_) => "invalid internal error".to_owned(),
    };
    if !env.exception_check().unwrap_or(false) {
        let _ = env.throw_new("java/lang/IllegalStateException", text);
    }
    none
}

fn many<'l>(env: &mut JNIEnv<'l>, f: impl FnOnce(&mut Jni<'_, 'l>) -> Outcome<Vec<Bytes>>) -> jobjectArray {
    run(env, std::ptr::null_mut(), |j| {
        let mut list = f(j)?;
        let out = j.0.new_object_array(list.len() as i32, "[B", JObject::null())?;
        for (i, bytes) in list.iter_mut().enumerate() {
            let item = j.0.byte_array_from_slice(bytes)?;
            zeroize::Zeroize::zeroize(bytes);
            j.0.set_object_array_element(&out, i as i32, &item)?;
            j.0.delete_local_ref(item)?;
        }
        Ok(out.into_raw())
    })
}

fn number(n: u32) -> Bytes {
    n.to_be_bytes().to_vec()
}
fn identity(bytes: &[u8]) -> Outcome<IdentityKeyPair> {
    Ok(IdentityKeyPair::try_from(bytes)?)
}

// Власні ключі

/// Нова особистість пристрою: [пара Curve25519, її відкритий ключ, пара ML-DSA-87, її відкритий ключ].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_identity<'l>(mut env: JNIEnv<'l>, _: JClass<'l>) -> jobjectArray {
    many(&mut env, |_| {
        let mut rng = OsRng.unwrap_err();
        let pair = IdentityKeyPair::generate(&mut rng);
        let pq = PqIdentityKeyPair::generate(&mut rng);
        Ok(vec![pair.serialize().into(), pair.identity_key().serialize().into(), pq.serialize().into(), pq.public_key().serialize().into()])
    })
}

/// Одноразовий ключ: [запис, відкритий ключ].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_preKey<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, id: jint) -> jobjectArray {
    many(&mut env, |_| {
        let pair = KeyPair::generate(&mut OsRng.unwrap_err());
        Ok(vec![PreKeyRecord::new(pos(id)?.into(), &pair).serialize()?, pair.public_key.serialize().into()])
    })
}

/// Підписаний ключ: [запис, відкритий ключ, підпис].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_signedKey<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, id: jint, millis: jlong) -> jobjectArray {
    many(&mut env, |j| {
        let own = identity(&j.secret(&own)?)?;
        let mut rng = OsRng.unwrap_err();
        let pair = KeyPair::generate(&mut rng);
        let public: Bytes = pair.public_key.serialize().into();
        let signature = own.private_key().calculate_signature(&public, &mut rng).map_err(|e| bad(&e.to_string()))?;
        let record = SignedPreKeyRecord::new(pos(id)?.into(), Timestamp::from_epoch_millis(millis as u64), &pair, &signature);
        Ok(vec![record.serialize()?, public, signature.into()])
    })
}

/// Постквантовий ключ ML-KEM-1024, одноразовий або довготривалий: [запис, відкритий ключ, підпис].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_kemKey<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, id: jint, millis: jlong) -> jobjectArray {
    many(&mut env, |j| {
        let own = identity(&j.secret(&own)?)?;
        let mut rng = OsRng.unwrap_err();
        let pair = KemPair::generate(KeyType::MLKEM1024, &mut rng);
        let public: Bytes = pair.public_key.serialize().into();
        let signature = own.private_key().calculate_signature(&public, &mut rng).map_err(|e| bad(&e.to_string()))?;
        let record = KyberPreKeyRecord::new(pos(id)?.into(), Timestamp::from_epoch_millis(millis as u64), &pair, &signature);
        Ok(vec![record.serialize()?, public, signature.into()])
    })
}

fn sign_both(own: &IdentityKeyPair, pq: &PqIdentityKeyPair, text: &[u8]) -> Outcome<Vec<Bytes>> {
    let mut rng = OsRng.unwrap_err();
    let first = pq.sign(text, &mut rng)?.serialize().into();
    Ok(vec![first, own.private_key().calculate_signature(text, &mut rng).map_err(|e| bad(&e.to_string()))?.into()])
}

fn binding(id: jint, key: &[u8], ids: &[u32], keys: &[Bytes]) -> Outcome<[u8; PQ_KEM_BINDING_LEN]> {
    if ids.len() != keys.len() { return Err(bad("keys")); }
    let all: Vec<(KyberPreKeyId, &[u8])> = ids.iter().zip(keys).map(|(i, k)| ((*i).into(), k.as_slice())).collect();
    Ok(pq_kem_binding(pos(id)?.into(), key, &all))
}

/// Підписує опубліковані ключі обома ключами особистості: [ML-DSA-87, XEdDSA].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_signBundle<'l>(
    mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, pq: JByteArray<'l>, signed_id: jint, signed: JByteArray<'l>,
    kem_id: jint, kem: JByteArray<'l>, ids: JIntArray<'l>, keys: JObjectArray<'l>,
) -> jobjectArray {
    many(&mut env, |j| {
        let own = identity(&j.secret(&own)?)?;
        let pq = PqIdentityKeyPair::deserialize(&j.secret(&pq)?)?;
        let signed = PublicKey::deserialize(&j.bytes(&signed)?).map_err(|e| bad(&e.to_string()))?;
        let digest = binding(kem_id, &j.bytes(&kem)?, &j.ints(&ids)?, &j.all(&keys)?)?;
        let text = pq_bundle_transcript(own.identity_key(), &pq.public_key(), pos(signed_id)?.into(), &signed, &digest);
        sign_both(&own, &pq, &text)
    })
}

// Сеанси

/// Перевіряє всі підписи чужих ключів і починає сеанс: [запис сеансу].
/// parts: ключ особистості, підписаний ключ, його підпис, одноразовий ключ, ключ KEM, його підпис, ключ ML-DSA, два підписи набору.
/// numbers: номери підписаного, одноразового й довготривалого ключа KEM та місце вибраного одноразового ключа KEM або -1.
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_start<'l>(
    mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, own_name: JString<'l>, own_device: jint, name: JString<'l>, device: jint,
    session: JByteArray<'l>, parts: JObjectArray<'l>, signed_id: jint, pre_id: jint, kem_id: jint, chosen: jint,
    ids: JIntArray<'l>, keys: JObjectArray<'l>, signatures: JObjectArray<'l>,
) -> jobjectArray {
    many(&mut env, |j| {
        let mut identities = Identities(identity(&j.secret(&own)?)?);
        let local = address(&j.text(&own_name)?, own_device)?;
        let remote = address(&j.text(&name)?, device)?;
        let session_bytes = j.maybe_secret(&session)?;
        let mut sessions = Sessions::new(session_bytes.as_deref().map(|s| s.to_vec()))?;
        let p: [Bytes; 9] = j.all(&parts)?.try_into().map_err(|_| bad("parts"))?;
        let ids = j.ints(&ids)?;
        let keys = j.all(&keys)?;
        let signatures = j.all(&signatures)?;
        if keys.len() != signatures.len() { return Err(bad("signatures")); }
        let curve = |b: &[u8]| PublicKey::deserialize(b).map_err(|e| bad(&e.to_string()));
        // Байт на початку ключа відрізняє ML-KEM від несумісного Kyber третього раунду
        let kem = |b: &[u8]| KemPublic::deserialize(b).map_err(Failure::from)
            .and_then(|k| if k.key_type() == KeyType::MLKEM1024 { Ok(k) } else { Err(bad("not ML-KEM-1024")) });
        let their = IdentityKey::decode(&p[0])?;
        let digest = binding(kem_id, &p[4], &ids, &keys)?;
        kem(&p[4])?;
        if !their.public_key().verify_signature(&p[4], &p[5]) { return Err(bad("KEM signature")); }
        for (key, signature) in keys.iter().zip(&signatures) {
            kem(key)?;
            if !their.public_key().verify_signature(key, signature) { return Err(bad("KEM signature")); }
        }
        let (kem_id, kem_key, kem_signature) = match usize::try_from(chosen) {
            Ok(i) => (*ids.get(i).ok_or_else(|| bad("choice"))?, kem(&keys[i])?, signatures[i].clone()),
            Err(_) => (pos(kem_id)?, kem(&p[4])?, p[5].clone()),
        };
        let bundle = PreKeyBundle::new(
            0, remote.device_id(), Some((pos(pre_id)?.into(), curve(&p[3])?)), pos(signed_id)?.into(), curve(&p[1])?, p[2].clone(),
            kem_id.into(), kem_key, kem_signature, their,
        )?.with_pq_identity(PqIdentityKey::deserialize(&p[6])?, PqSignature::deserialize(&p[7])?, p[8].clone(), digest.to_vec());
        now(process_prekey_bundle(&remote, &local, &mut sessions, &mut identities, &bundle, SystemTime::now(), &mut OsRng.unwrap_err()))?;
        Ok(vec![sessions.bytes()?])
    })
}

/// Шифрує: [повідомлення, запис сеансу, один байт: 1, якщо повідомлення починає сеанс].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_encrypt<'l>(
    mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, own_name: JString<'l>, own_device: jint, name: JString<'l>, device: jint,
    session: JByteArray<'l>, text: JByteArray<'l>,
) -> jobjectArray {
    many(&mut env, |j| {
        let mut identities = Identities(identity(&j.secret(&own)?)?);
        let local = address(&j.text(&own_name)?, own_device)?;
        let remote = address(&j.text(&name)?, device)?;
        let session_bytes = j.maybe_secret(&session)?;
        let mut sessions = Sessions::new(session_bytes.as_deref().map(|s| s.to_vec()))?;
        let text = j.secret(&text)?;
        let m = now(message_encrypt(&text, &remote, &local, &mut sessions, &mut identities, SystemTime::now(), &mut OsRng.unwrap_err()))?;
        let is_first = m.message_type() == CiphertextMessageType::PreKey;
        Ok(vec![m.serialize().to_vec(), sessions.bytes()?, vec![is_first.into()]])
    })
}

/// Що потрібно для повідомлення, яке починає сеанс: [ключ особистості, номер одноразового ключа або нічого, підписаного, KEM, базовий ключ].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_inspect<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, message: JByteArray<'l>) -> jobjectArray {
    many(&mut env, |j| {
        let m = PreKeySignalMessage::try_from(j.bytes(&message)?.as_slice())?;
        let kem = m.kyber_pre_key_id().ok_or_else(|| bad("no KEM key"))?;
        Ok(vec![
            m.identity_key().serialize().into(), m.pre_key_id().map(|i| number(i.into())).unwrap_or_default(),
            number(m.signed_pre_key_id().into()), number(kem.into()), m.base_key().serialize().into(),
        ])
    })
}

/// Розшифровує: [текст, запис сеансу, байт: 1, якщо використано власні ключі, лічильник повідомлень, ключ храповика].
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_decrypt<'l>(
    mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, own_name: JString<'l>, own_device: jint, name: JString<'l>, device: jint,
    session: JByteArray<'l>, message: JByteArray<'l>, is_first: jboolean, pre: JByteArray<'l>, signed: JByteArray<'l>, kem: JByteArray<'l>,
) -> jobjectArray {
    many(&mut env, |j| {
        let mut identities = Identities(identity(&j.secret(&own)?)?);
        let local = address(&j.text(&own_name)?, own_device)?;
        let remote = address(&j.text(&name)?, device)?;
        let session_bytes = j.maybe_secret(&session)?;
        let mut sessions = Sessions::new(session_bytes.as_deref().map(|s| s.to_vec()))?;
        let message = j.bytes(&message)?;
        let mut rng = OsRng.unwrap_err();
        let kem_bytes = j.maybe_secret(&kem)?;
        let pre_bytes = j.maybe_secret(&pre)?;
        let signed_bytes = j.maybe_secret(&signed)?;
        let mut kem_keys = KemKeys(kem_bytes.as_deref().map(|b| KyberPreKeyRecord::deserialize(b)).transpose()?, false);
        let mut pre_keys = PreKeys(pre_bytes.as_deref().map(|b| PreKeyRecord::deserialize(b)).transpose()?, false);
        let signed_keys = SignedKeys(signed_bytes.as_deref().map(|b| SignedPreKeyRecord::deserialize(b)).transpose()?);
        let first;
        let plain;
        let (text, m) = if is_first != 0 {
            first = PreKeySignalMessage::try_from(message.as_slice())?;
            (now(message_decrypt_prekey(&first, &remote, &local, &mut sessions, &mut identities, &mut pre_keys, &signed_keys, &mut kem_keys, &mut rng))?, first.message())
        } else {
            plain = SignalMessage::try_from(message.as_slice())?;
            (now(message_decrypt_signal(&plain, &remote, &local, &mut sessions, &mut identities, &mut rng))?, &plain)
        };
        Ok(vec![text, sessions.bytes()?, vec![(pre_keys.1 || kem_keys.1).into()], number(m.counter()), m.sender_ratchet_key().serialize().into()])
    })
}

// Підпис початку сеансу

fn entries<'a>(names: &'a [String], devices: &[u32], messages: &'a [Bytes]) -> Outcome<Vec<KexAuthEntry<'a>>> {
    if names.len() != devices.len() || names.len() != messages.len() { return Err(bad("entries")); }
    Ok(names.iter().zip(devices).zip(messages).map(|((name, device), message)| KexAuthEntry {
        recipient_jid: name, recipient_device_id: *device, prekey_message: message,
    }).collect())
}

/// [ML-DSA-87, XEdDSA] для повідомлень, що починають сеанси.
#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_signStart<'l>(
    mut env: JNIEnv<'l>, _: JClass<'l>, own: JByteArray<'l>, pq: JByteArray<'l>, own_name: JString<'l>, own_device: jint,
    names: JObjectArray<'l>, devices: JIntArray<'l>, messages: JObjectArray<'l>,
) -> jobjectArray {
    many(&mut env, |j| {
        let own = identity(&j.secret(&own)?)?;
        let pq = PqIdentityKeyPair::deserialize(&j.secret(&pq)?)?;
        let (names, devices, messages) = (j.texts(&names)?, j.ints(&devices)?, j.all(&messages)?);
        let text = pq_kex_auth_transcript(&j.text(&own_name)?, pos(own_device)?, own.identity_key(), &pq.public_key(), &entries(&names, &devices, &messages)?);
        sign_both(&own, &pq, &text)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_jabberx_core_PqNative_checkStart<'l>(
    mut env: JNIEnv<'l>, _: JClass<'l>, name: JString<'l>, device: jint, key: JByteArray<'l>, pq: JByteArray<'l>,
    first: JByteArray<'l>, second: JByteArray<'l>, names: JObjectArray<'l>, devices: JIntArray<'l>, messages: JObjectArray<'l>,
) -> jboolean {
    run(&mut env, 0, |j| {
        let key = IdentityKey::decode(&j.bytes(&key)?)?;
        let (names, devices, messages) = (j.texts(&names)?, j.ints(&devices)?, j.all(&messages)?);
        Ok(pq_kex_auth_verify(&j.text(&name)?, pos(device)?, &key, &j.bytes(&pq)?, &j.bytes(&first)?, &j.bytes(&second)?, &entries(&names, &devices, &messages)?).into())
    })
}
