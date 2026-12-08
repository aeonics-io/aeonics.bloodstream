package aeonics.oidc;

import java.math.BigInteger;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import aeonics.data.Data;
import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.manager.Timeout.Tracker;
import aeonics.manager.Vault;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.oidc.op.OidcProvider;
import aeonics.util.Json;
import aeonics.util.StringUtils;

public class Common
{
	private Common() { /* no instances */ }
	
	/**
	 * Verifies a PKCE code_verifier against a stored code_challenge (RFC 7636 sec. 4.6).
	 * Both comparisons are constant time. A missing method (null or empty) is "plain" (RFC 7636 sec. 4.3),
	 * any method other than "S256" or "plain" fails closed: nothing verifies.
	 * @param method the challenge method: "S256", "plain", or null or empty for plain
	 * @param verifier the code_verifier presented at redemption
	 * @param challenge the code_challenge stored at initiation
	 * @return true if the verifier matches the challenge
	 * @throws Exception if SHA-256 is unavailable
	 */
	public static boolean verifyPkce(String method, String verifier, String challenge) throws Exception
	{
		if( verifier == null || verifier.isBlank() || challenge == null || challenge.isBlank() ) return false;
		if( method == null || method.isEmpty() || "plain".equals(method) )
			return MessageDigest.isEqual(verifier.getBytes(StandardCharsets.US_ASCII), challenge.getBytes(StandardCharsets.US_ASCII));
		if( !"S256".equals(method) ) return false;

		String computed = pkceChallenge(verifier);
		return MessageDigest.isEqual(computed.getBytes(StandardCharsets.US_ASCII), challenge.getBytes(StandardCharsets.US_ASCII));
	}
	
	/**
	 * Splits a space separated scope into its scope tokens. Empty tokens (repeated, leading or trailing spaces)
	 * are removed: an empty scope means nothing.
	 * @param scope the scope, may be null
	 * @return the scope tokens
	 */
	public static String[] scopes(String scope)
	{
		if( scope == null ) return new String[0];
		return Arrays.stream(StringUtils.split(scope, " ")).filter((s) -> !s.isEmpty()).toArray(String[]::new);
	}
	
	/**
	 * Tells whether a url is served by the platform itself: the same scheme, host and port as the platform issuer, a
	 * missing port being the default one of the scheme. Only such a url is called without checking the certificate of
	 * the server, which may be self-signed; a url whose host merely starts the same way is checked as any other.
	 * @param url the url
	 * @return whether the url is served by the platform itself
	 */
	public static boolean isPlatformUrl(String url)
	{
		try
		{
			URI target = new URI(url);
			URI platform = new URI(OP_ISSUER_URL);
			if( target.getScheme() == null || target.getHost() == null || platform.getScheme() == null || platform.getHost() == null ) return false;
			return target.getScheme().equalsIgnoreCase(platform.getScheme())
				&& target.getHost().equalsIgnoreCase(platform.getHost())
				&& port(target) == port(platform);
		}
		catch(Exception e) { return false; }
	}
	
	private static int port(URI uri)
	{
		if( uri.getPort() >= 0 ) return uri.getPort();
		return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
	}
	
	/**
	 * The S256 challenge of a PKCE verifier: BASE64URL(SHA256(ASCII(code_verifier))), without padding (RFC 7636 section 4.2)
	 * @param verifier the verifier
	 * @return the challenge
	 * @throws Exception if SHA-256 is not available
	 */
	public static String pkceChallenge(String verifier) throws Exception
	{
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest(verifier.getBytes(StandardCharsets.US_ASCII)));
	}
	
	/**
	 * Issuer Identifier for the Issuer of the response. 
	 * The iss value is a case-sensitive URL using the https scheme that contains scheme, host, and optionally, 
	 * port number and path components and no query or fragment components.
	 */
	public static String OP_ISSUER_URL = "https://localhost";
	
	/**
	 * lifetime validity of the access token in seconds
	 */
	public static long OP_ACCESS_TOKEN_TTL = 86400;
	
	/**
	 * lifetime validity of the id token in seconds
	 */
	public static long OP_ID_TOKEN_TTL = 300;
	
	/**
	 * lifetime validity of the refresh token in seconds
	 */
	public static long OP_REFRESH_TOKEN_TTL = 2592000;
	
	/**
	 * lifetime validity of the authentication flow in seconds
	 */
	public static long OP_AUTH_CODE_TTL = 180;
	
	/**
	 * The prefix of a ticket that links an external sign-in to a signed-in user, kept with the pending sign-in requests
	 */
	public static final String LINK_TICKET_PREFIX = "link-";
	
	/**
	 * Returns the hash of the bearer token a request is authenticated with, so that a link can be tied to that
	 * session without keeping the token itself
	 * @param request the request
	 * @return the hash of the token value, or null when the request carries no token
	 */
	public static String bearerHash(Message request)
	{
		Object token = request == null ? null : request.metadata().get("token").get();
		if( !(token instanceof Token) ) return null;
		return Manager.of(Security.class).hash(((Token) token).value());
	}
	
	/**
	 * Returns the kind of a sign-in provider as shown to people: <code>local</code> for the password provider,
	 * <code>oidc</code> for an external OpenID provider, <code>other</code> otherwise
	 * @param provider the provider
	 * @return the kind of provider
	 */
	public static String providerType(Provider.Type provider)
	{
		if( provider instanceof Provider.Local.Type ) return "local";
		if( provider instanceof OidcProvider.Type ) return "oidc";
		return "other";
	}
	
	/**
	 * maximum number of unfinished pending authentication requests
	 */
	public static int OP_AUTH_CODE_MAX = 5000;
	
	/**
	 * The signing key of this OP, or null until it is loaded: one value, so that a token is never signed with one key
	 * and named after another while the key changes
	 */
	private static volatile SigningKey OP_KEY = null;

	/**
	 * The name of the vault entry that holds the signing key the system manages
	 */
	public static final String OP_KEY_VAULT = "oidc.op.jwt.private";

	/**
	 * The name of the security configuration parameter that names a signing key file, empty when the system manages the
	 * key in the vault
	 */
	public static final String OP_KEY_CONFIG = "oidc.op.jwt.private";

	/**
	 * The size of the signing keys the system generates, and the least size of a signing key
	 */
	public static final int OP_KEY_BITS = 4096;

	/**
	 * Returns the signing key of this OP
	 * @return the signing key, or null until it is loaded
	 */
	public static SigningKey signingKey()
	{
		return OP_KEY;
	}

	/**
	 * The signing key of this OP: the private key that signs the id tokens, its public key and its key id
	 */
	public static final class SigningKey
	{
		/**
		 * The private key that signs the id tokens
		 */
		public final PrivateKey privateKey;

		/**
		 * The public key that verifies them, derived from the private key so that the two always match
		 */
		public final RSAPublicKey publicKey;

		/**
		 * The key id: the JWK thumbprint of the public key (RFC 7638), so that another key always has another id
		 */
		public final String kid;

		/**
		 * Loads a signing key
		 * @param encoded the PKCS#8 RSA private key, base64 encoded, with or without its PEM armor
		 * @throws IllegalArgumentException if the value is not an RSA private key that carries its public exponent
		 */
		public SigningKey(String encoded)
		{
			try
			{
				String text = encoded.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
				PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(text)));
				if( !(key instanceof RSAPrivateCrtKey) )
					throw new IllegalArgumentException("The signing key does not carry its public exponent");
				RSAPrivateCrtKey crt = (RSAPrivateCrtKey) key;

				if( crt.getModulus().bitLength() < OP_KEY_BITS )
					throw new IllegalArgumentException("The signing key has " + crt.getModulus().bitLength() + " bits, at least " + OP_KEY_BITS + " are required");
				
				this.privateKey = key;
				this.publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));

				// the members in lexicographic order and without spaces, as the thumbprint requires
				String members = "{\"e\":\"" + jwk(publicKey.getPublicExponent()) + "\",\"kty\":\"RSA\",\"n\":\"" + jwk(publicKey.getModulus()) + "\"}";
				this.kid = Base64.getUrlEncoder().withoutPadding().encodeToString(
					MessageDigest.getInstance("SHA-256").digest(members.getBytes(StandardCharsets.US_ASCII)));
			}
			catch(IllegalArgumentException e) { throw e; }
			catch(GeneralSecurityException e) { throw new IllegalArgumentException("Invalid signing key: " + e.getMessage(), e); }
		}
	}

	// every change of the signing key holds the lock of this class, so that the key in use is always the one the vault
	// or the configuration names, whatever the order in which a rotation and a configuration change run
	
	/**
	 * Makes the key the system manages in the vault the signing key of this OP, a new one when the vault holds none
	 */
	public static synchronized void useManagedKey()
	{
		Data stored = Manager.of(Vault.class).get(OP_KEY_VAULT);
		if( stored == null || stored.isEmpty() )
		{
			SigningKey key = generate();
			storeManagedKey(key);
			OP_KEY = key;
		}
		else
			OP_KEY = new SigningKey(stored.asString());
	}
	
	/**
	 * Stores a key in the vault as the key the system manages, without using it yet
	 * @param key the key
	 */
	public static synchronized void storeManagedKey(SigningKey key)
	{
		Manager.of(Vault.class).set(OP_KEY_VAULT, Data.of(Base64.getEncoder().encodeToString(key.privateKey.getEncoded())));
	}
	
	/**
	 * Makes the key of a key file the signing key of this OP
	 * @param file the key file
	 * @throws IOException if the file cannot be read
	 * @throws IllegalArgumentException if the file does not hold a valid signing key
	 */
	public static synchronized void useKeyFile(Path file) throws IOException
	{
		OP_KEY = new SigningKey(new String(Files.readAllBytes(file), StandardCharsets.US_ASCII));
	}
	
	/**
	 * Replaces the signing key of this OP by a new one and uses it at once: in the vault when the system manages the
	 * key, in the key file when the configuration names one. The previous key is gone: the tokens it signed no longer
	 * verify.
	 * @return the new signing key
	 * @throws IllegalStateException if the key file cannot be replaced, in which case the signing key is unchanged
	 */
	public static synchronized SigningKey rotate()
	{
		String file = Manager.of(Config.class).get(Security.class, OP_KEY_CONFIG).asString();
		if( file.isEmpty() )
		{
			SigningKey key = generate();
			storeManagedKey(key);
			OP_KEY = key;
			return key;
		}
		
		// a key file reached through a symbolic link is the file the link points to: that file is replaced
		Path target;
		try { target = Paths.get(file).toRealPath(); }
		catch(IOException e) { throw new IllegalStateException("The signing key file " + file + " cannot be found: " + e.getMessage(), e); }
		if( !Files.isRegularFile(target) )
			throw new IllegalStateException("The signing key file " + file + " is not a file");
		
		SigningKey key = generate();
		String pem = "-----BEGIN PRIVATE KEY-----\n"
			+ Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.privateKey.getEncoded())
			+ "\n-----END PRIVATE KEY-----\n";
		
		// the new content is written next to the file and moved over it, so the file always holds a whole key
		Path temporary = null;
		try
		{
			Path folder = target.toAbsolutePath().getParent();
			temporary = Files.createTempFile(folder, ".signing-key", ".tmp");
			Files.write(temporary, pem.getBytes(StandardCharsets.US_ASCII));
			PosixFileAttributeView posix = Files.getFileAttributeView(target, PosixFileAttributeView.class);
			if( posix != null )
			{
				PosixFileAttributes attributes = posix.readAttributes();
				Files.setPosixFilePermissions(temporary, attributes.permissions());
				// the group may only be kept when the system user belongs to it: the permissions are what protect the key
				try { Files.getFileAttributeView(temporary, PosixFileAttributeView.class).setGroup(attributes.group()); }
				catch(IOException ignore) { /* the file keeps the group of the system user */ }
			}
			Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		}
		catch(IOException | RuntimeException e)
		{
			if( temporary != null ) try { Files.deleteIfExists(temporary); } catch(IOException ignore) { /* the failure is reported */ }
			throw new IllegalStateException("The signing key file " + file + " could not be replaced: " + e.getMessage(), e);
		}
		
		OP_KEY = key;
		return key;
	}
	
	/**
	 * Generates a new key of the size the system generates
	 * @return the new key
	 */
	private static SigningKey generate()
	{
		try
		{
			KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
			generator.initialize(OP_KEY_BITS);
			return new SigningKey(Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded()));
		}
		catch(GeneralSecurityException e) { throw new IllegalStateException("No RSA key generator", e); }
	}
	
	/**
	 * The error handler of the OAuth 2.0 protocol endpoints: a request refused for its content answers 400 with an
	 * OAuth error body (invalid_request unless it names its own), the form of the protocol error responses (RFC 6749
	 * sec. 5.2), where other endpoints answer 422. Any other failure goes on unchanged.
	 * @param params the parameters
	 * @param user the user
	 * @param error the failure
	 * @return nothing: the failure is thrown again
	 * @throws HttpException the refusal, in the protocol form
	 */
	public static Object protocolError(Data params, User.Type user, Throwable error) throws HttpException
	{
		if( !(error instanceof HttpException) || ((HttpException) error).code != 422 ) return null;
		// an answer already in the protocol form is kept, with the protocol status
		Data data = ((HttpException) error).data;
		if( data != null && data.isMap() && data.get("error").isString() && !data.isEmpty("error") ) throw new HttpException(400, data);
		throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", error.getMessage()));
	}
	
	/**
	 * Encodes a key number as a JWK value (RFC 7518 sec. 6.3.1): the base64url encoding, without padding, of its
	 * unsigned big-endian bytes, so without the leading zero byte a positive number may carry as its sign
	 * @param value the non-negative number
	 * @return the encoded value
	 */
	public static String jwk(BigInteger value)
	{
		byte[] bytes = value.toByteArray();
		if( bytes.length > 1 && bytes[0] == 0 ) bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	/**
	 * The locks of the pending values, shared by every store: a fixed set, so that nothing accumulates
	 */
	private static final Object[] LOCKS = new Object[64];
	static { for( int i = 0; i < LOCKS.length; i++ ) LOCKS[i] = new Object(); }
	
	/**
	 * Returns the lock of a pending value (a code, a ticket, a refresh token). A step that reads the value, checks it
	 * and writes it back holds this lock throughout, so that two concurrent uses of the same value run one after the
	 * other. The lock is shared with other values: it is held for the time of one step only, and a step holding it never
	 * takes the lock of another value, which could wait on a step holding that one.
	 * @param value the pending value
	 * @return the lock
	 */
	public static Object lock(String value)
	{
		return LOCKS[(value == null ? 0 : value.hashCode()) & (LOCKS.length - 1)];
	}
	
	/**
	 * Returns the storage to store all the tokens and code
	 * @return the storage to store all the tokens and code
	 */
	private static Storage.Type storage()
	{
		return Registry.of(Storage.class).get(Manager.of(Config.class).get(Security.class, "oidc.op.storage").asString());
	}

	/**
	 * the timeout tracker
	 */
	public static Tracker<Void> tracker = new Tracker<Void>("OAuth Token Timeout Tracker")
	{
		private long next = 0;
		public long delay()
		{
			if( next == 0 || next < System.currentTimeMillis() ) checkNow();
			return next - System.currentTimeMillis();
		}
		
		private void checkNow()
		{
			final Long now = System.currentTimeMillis();
			AtomicLong min = new AtomicLong(Math.min(OP_REFRESH_TOKEN_TTL*1000, OP_AUTH_CODE_TTL*1000));
			
			Storage.Type storage = storage();
			if( storage == null )
			{
				Common.Code.local.entrySet().removeIf((t) -> 
				{
					if( t == null ) return true;
					long left = (t.getValue().asLong("_time") + OP_AUTH_CODE_TTL*1000) - now;
					
					if( left <= 0 ) return true;
					else
					{
						min.set(Math.min(min.get(), left));
						return false;
					}
				});
				
				Common.Refresh.local.entrySet().removeIf((t) -> 
				{
					if( t == null ) return true;
					
					long left = (t.getValue().asLong("_time") + OP_REFRESH_TOKEN_TTL*1000) - now;
					
					if( left <= 0 ) return true;
					else
					{
						min.set(Math.min(min.get(), left));
						return false;
					}
				});
				
				Common.Issued.local.entrySet().removeIf((t) ->
				{
					if( t == null ) return true;

					long left = (t.getValue().asLong("_time") + OP_ACCESS_TOKEN_TTL*1000) - now;

					if( left <= 0 ) return true;
					else
					{
						min.set(Math.min(min.get(), left));
						return false;
					}
				});

				Common.Consent.local.entrySet().removeIf((c) ->
				{
					if( c == null ) return true;

					long left = (c.getValue().asLong("_time") + OP_REFRESH_TOKEN_TTL*1000) - now;

					if( left <= 0 ) return true;
					else
					{
						min.set(Math.min(min.get(), left));
						return false;
					}
				});

				Common.AppCode.local.entrySet().removeIf((t) ->
				{
					if( t == null ) return true;
					long left = (t.getValue().asLong("_time") + OP_AUTH_CODE_TTL*1000) - now;

					if( left <= 0 ) return true;
					else
					{
						min.set(Math.min(min.get(), left));
						return false;
					}
				});
			}
			else
			{
				for( String code : storage.list(Common.Code.path) )
				{
					Data m = storage.getData(code);
					if( m == null || m.isEmpty() ) continue;
					
					long left = (m.asLong("_time") + OP_AUTH_CODE_TTL*1000) - now;
					
					if( left <= 0 ) storage.remove(code);
					else min.set(Math.min(min.get(), left));
				}
				
				for( String token : storage.list(Common.Refresh.path) )
				{
					Data m = storage.getData(token);
					if( m == null || m.isEmpty() ) continue;
					
					long left = (m.asLong("_time") + OP_REFRESH_TOKEN_TTL*1000) - now;
					
					if( left <= 0 ) storage.remove(token);
					else min.set(Math.min(min.get(), left));
				}
				
				for( String token : storage.list(Common.Issued.path) )
				{
					Data m = storage.getData(token);
					if( m == null || m.isEmpty() ) continue;

					long left = (m.asLong("_time") + OP_ACCESS_TOKEN_TTL*1000) - now;

					if( left <= 0 ) storage.remove(token);
					else min.set(Math.min(min.get(), left));
				}

				for( String consent : storage.list(Common.Consent.path) )
				{
					Data m = storage.getData(consent);
					if( m == null || m.isEmpty() ) continue;

					long left = (m.asLong("_time") + OP_REFRESH_TOKEN_TTL*1000) - now;

					if( left <= 0 ) storage.remove(consent);
					else min.set(Math.min(min.get(), left));
				}

				for( String code : storage.list(Common.AppCode.path) )
				{
					Data m = storage.getData(code);
					if( m == null || m.isEmpty() ) continue;

					long left = (m.asLong("_time") + OP_AUTH_CODE_TTL*1000) - now;

					if( left <= 0 ) storage.remove(code);
					else min.set(Math.min(min.get(), left));
				}
			}
			
			if( min.get() <= 0 ) min.set(Math.min(OP_REFRESH_TOKEN_TTL*1000, OP_AUTH_CODE_TTL*1000));
			next = now + min.get();
		}
	};
	
	public static class Code
	{
		private Code() { /* no instances */ }
		
		static ConcurrentHashMap<String, Data> local = new ConcurrentHashMap<>();
		
		public static String path = "code/";
		
		/**
		 * Tells whether a pending code already has its signed-in user, or its consent: such a code is never signed in again
		 * @param data the state of the code
		 * @return whether the sign-in of the code is done
		 */
		public static boolean signedIn(Data data)
		{
			return data.asBool("consented") || (!data.isEmpty("user") && !User.ANONYMOUS.id().equals(data.asString("user")));
		}
		
		public static void put(String code, Data state)
		{
			Storage.Type storage = storage();
			if( storage != null )
				storage.put(path + code, state);
			else
				local.put(code, state);
		}
		
		public static Data get(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + code);
				if( m == null || m.length == 0 ) return null;
				return Json.decode(new String(m));
			}
			else
				return local.get(code);
		}
		
		public static Data remove(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				// read and removed as one step: a value is consumed once
				synchronized( lock(code) )
				{
					byte[] m = storage.get(path + code);
					if( m == null ) return null;
					
					storage.remove(path + code);
					return Json.decode(new String(m));
				}
			}
			else
				return local.remove(code);
		}
		
		public static int count()
		{
			Storage.Type storage = storage();
			if( storage != null )
				return storage.tree(path).size();
			else
				return local.size();
		}
	}
	
	public static class Refresh
	{
		private Refresh() { /* no instances */ }
		
		static ConcurrentHashMap<String, Data> local = new ConcurrentHashMap<>();
		
		public static String path = "refresh/";
		
		public static void put(String code, Data state)
		{
			Storage.Type storage = storage();
			if( storage != null )
				storage.put(path + code, state);
			else
				local.put(code, state);
		}
		
		public static Data get(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + code);
				if( m == null || m.length == 0 ) return null;
				return Json.decode(new String(m));
			}
			else
				return local.get(code);
		}
		
		public static Data remove(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				// read and removed as one step: a value is consumed once
				synchronized( lock(code) )
				{
					byte[] m = storage.get(path + code);
					if( m == null ) return null;
					
					storage.remove(path + code);
					return Json.decode(new String(m));
				}
			}
			else
				return local.remove(code);
		}
		
		public static int count()
		{
			Storage.Type storage = storage();
			if( storage != null )
				return storage.tree(path).size();
			else
				return local.size();
		}
	}
	
	/**
	 * The client each access token was issued to, so that a client revokes only its own tokens.
	 * Entries expire at the latest after OP_ACCESS_TOKEN_TTL, the longest life of the token they name.
	 */
	public static class Issued
	{
		private Issued() { /* no instances */ }
		
		static ConcurrentHashMap<String, Data> local = new ConcurrentHashMap<>();
		
		public static String path = "issued/";
		
		public static void put(String token, String client)
		{
			Data state = Data.map().put("client", client).put("_time", System.currentTimeMillis());
			Storage.Type storage = storage();
			if( storage != null )
				storage.put(path + token, state);
			else
				local.put(token, state);
		}
		
		/**
		 * Records the app of the sign-in broker that received the token: the client it was issued to stays as it was
		 * @param token the access token, issued to a client
		 * @param app the client id of the app
		 */
		public static void app(String token, String app)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + token);
				if( m == null || m.length == 0 ) return;
				storage.put(path + token, Json.decode(new String(m)).put("app", app));
			}
			else
			{
				Data state = local.get(token);
				if( state != null ) state.put("app", app);
			}
		}
		
		/**
		 * @param token the access token
		 * @return the client id of the app of the sign-in broker that received the token, or null if none did
		 */
		public static String app(String token)
		{
			Data state;
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + token);
				if( m == null || m.length == 0 ) return null;
				state = Json.decode(new String(m));
			}
			else
				state = local.get(token);
			
			if( state == null || state.isEmpty("app") ) return null;
			return state.asString("app");
		}
		
		/**
		 * @param token the access token
		 * @return the id of the client the token was issued to, or null if it is unknown
		 */
		public static String client(String token)
		{
			Data state;
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + token);
				if( m == null || m.length == 0 ) return null;
				state = Json.decode(new String(m));
			}
			else
				state = local.get(token);
			
			if( state == null || state.isEmpty("client") ) return null;
			return state.asString("client");
		}
		
		public static void remove(String token)
		{
			Storage.Type storage = storage();
			if( storage != null )
				storage.remove(path + token);
			else
				local.remove(token);
		}
	}
	
	public static class Consent
	{
		private Consent() { /* no instances */ }
		
		static ConcurrentHashMap<String, Data> local = new ConcurrentHashMap<>();
		
		public static String path = "consent/";
		
		/**
		 * Tells whether a user has granted a client every scope asked: a consent remembers the scopes it granted, and a
		 * request for any other scope asks the user again
		 * @param user the user id
		 * @param client the client id
		 * @param scope the scopes asked, space separated
		 * @return whether every scope asked is granted
		 */
		public static boolean covers(String user, String client, String scope)
		{
			Data consent = get(user + "_" + client);
			if( consent == null ) return false;
			Set<String> granted = new HashSet<String>();
			if( consent.isList("scopes") )
				for( Data s : consent.get("scopes") ) granted.add(s.asString());
			return granted.containsAll(Arrays.asList(scopes(scope)));
		}
		
		/**
		 * Remembers the consent of a user to a client for the given scopes, added to those already granted
		 * @param user the user id
		 * @param client the client id
		 * @param scope the scopes granted, space separated
		 */
		public static void grant(String user, String client, String scope)
		{
			String key = user + "_" + client;
			// a monitor of its own: the consent step already holds the lock of its code, and a step holding a lock of
			// the shared pool never takes another one
			synchronized( Consent.class )
			{
				Set<String> granted = new TreeSet<String>(Arrays.asList(scopes(scope)));
				Data consent = get(key);
				if( consent != null && consent.isList("scopes") )
					for( Data s : consent.get("scopes") ) granted.add(s.asString());
				Data scopes = Data.list();
				for( String s : granted ) scopes.add(s);
				put(key, Data.map().put("_time", System.currentTimeMillis()).put("scopes", scopes));
			}
		}
		
		public static void put(String code, Data state)
		{
			Storage.Type storage = storage();
			if( storage != null )
				storage.put(path + code, state);
			else
				local.put(code, state);
		}
		
		public static Data get(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + code);
				if( m == null || m.length == 0 ) return null;
				return Json.decode(new String(m));
			}
			else
				return local.get(code);
		}
		
		public static Data remove(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				// read and removed as one step: a value is consumed once
				synchronized( lock(code) )
				{
					byte[] m = storage.get(path + code);
					if( m == null ) return null;
					
					storage.remove(path + code);
					return Json.decode(new String(m));
				}
			}
			else
				return local.remove(code);
		}
		
		public static int count()
		{
			Storage.Type storage = storage();
			if( storage != null )
				return storage.tree(path).size();
			else
				return local.size();
		}
	}

	/**
	 * Persistent registry of public client applications registered against the RP (identity broker).
	 * Each entry is keyed by client_id and is durable: it is never expired by the timeout tracker.
	 */
	public static class App
	{
		private App() { /* no instances */ }

		static ConcurrentHashMap<String, Data> local = new ConcurrentHashMap<>();

		public static String path = "app/";

		public static void put(String clientId, Data registration)
		{
			Storage.Type storage = storage();
			if( storage != null )
				storage.put(path + clientId, registration);
			else
				local.put(clientId, registration);
		}

		public static Data get(String clientId)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + clientId);
				if( m == null || m.length == 0 ) return null;
				return Json.decode(new String(m));
			}
			else
				return local.get(clientId);
		}

		/**
		 * Whether an app was registered by the platform itself at boot (its panel and console), not by a user
		 * @param clientId the client id of the app
		 * @return true for an app of the platform
		 */
		public static boolean platform(String clientId)
		{
			Data registration = get(clientId);
			return registration != null && registration.asBool("platform");
		}
		
		public static Data remove(String clientId)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + clientId);
				if( m == null ) return null;

				storage.remove(path + clientId);
				return Json.decode(new String(m));
			}
			else
				return local.remove(clientId);
		}

		public static Data list()
		{
			Data result = Data.list();
			Storage.Type storage = storage();
			if( storage != null )
			{
				for( String key : storage.list(path) )
				{
					Data m = storage.getData(key);
					if( m == null || m.isEmpty() ) continue;
					result.add(m);
				}
			}
			else
				for( Data m : local.values() ) result.add(m);
			return result;
		}
	}

	/**
	 * Short-lived one-time authorization codes issued by the RP to registered apps for the PKCE handoff.
	 * Entries are single-use and expire after OP_AUTH_CODE_TTL.
	 */
	public static class AppCode
	{
		private AppCode() { /* no instances */ }

		static ConcurrentHashMap<String, Data> local = new ConcurrentHashMap<>();

		public static String path = "appcode/";

		public static void put(String code, Data state)
		{
			Storage.Type storage = storage();
			if( storage != null )
				storage.put(path + code, state);
			else
				local.put(code, state);
		}

		public static Data get(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				byte[] m = storage.get(path + code);
				if( m == null || m.length == 0 ) return null;
				return Json.decode(new String(m));
			}
			else
				return local.get(code);
		}

		public static Data remove(String code)
		{
			Storage.Type storage = storage();
			if( storage != null )
			{
				// read and removed as one step: a value is consumed once
				synchronized( lock(code) )
				{
					byte[] m = storage.get(path + code);
					if( m == null ) return null;

					storage.remove(path + code);
					return Json.decode(new String(m));
				}
			}
			else
				return local.remove(code);
		}
	}
}
