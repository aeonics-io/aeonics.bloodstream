package aeonics.oidc.op;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.security.Group;
import aeonics.entity.security.Multifactor;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Role;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.oidc.Common;
import aeonics.oidc.TOTP;
import aeonics.oidc.rp.RelyingParty;
import aeonics.template.Parameter;
import aeonics.template.Template;
import aeonics.util.Json;
import aeonics.util.Tuples.Tuple;

@SuppressWarnings("unused")
public class Endpoints 
{
	private Endpoints() { /* no instances */ }

	/** the scopes every token of the OP holds, whatever the scopes asked */
	private static final String[] BASE_SCOPES = { "topic", "http" };
	
	/**
	 * Validates the input scope based on the existing roles available for that registered client
	 * @param client the registered client
	 * @param scope the requested scope
	 * @return the normalized scope with unavailable roles are removed
	 */
	private static String validateScope(RelyingParty.Type client, String scope, User.Type user)
	{
		Objects.requireNonNull(client);
		Objects.requireNonNull(user);
		
		StringJoiner sj = new StringJoiner(" ");
		for( String s : BASE_SCOPES ) sj.add(s);
		String[] scopes = Common.scopes(scope);
		for( String s : scopes )
		{
			Role.Type r = Registry.of(Role.class).get(s);
			if( r != null && client.hasScope(r.id()) && user.hasRole(r) ) sj.add(s);
		}
		
		return sj.toString();
	}
	
	/**
	 * The validity of an access token: OP_ACCESS_TOKEN_TTL, but never beyond the end of its session,
	 * OP_REFRESH_TOKEN_TTL after the sign-in
	 * @param since the start of the session in milliseconds
	 * @return the validity in milliseconds
	 */
	private static long validity(long since)
	{
		// a validity of 0 would never expire: at least one millisecond
		long end = since + Common.OP_REFRESH_TOKEN_TTL * 1000L - System.currentTimeMillis();
		return Math.max(1L, Math.min(Common.OP_ACCESS_TOKEN_TTL * 1000L, end));
	}
	
	/**
	 * Issues an access token to a client on behalf of a user, and records the client it was issued to
	 * @param client the client
	 * @param user the user
	 * @param scope the validated scope
	 * @param validity the validity in milliseconds
	 * @return the access token value
	 */
	private static String accessToken(RelyingParty.Type client, User.Type user, String scope, long validity)
	{
		String token = Manager.of(Security.class).generateToken(user, validity, false, Common.scopes(scope)).value();
		Common.Issued.put(token, client.id());
		return token;
	}
	
	/**
	 * Issues a refresh token for an access token. The time is the start of the session: a refresh keeps it,
	 * so that the session ends OP_REFRESH_TOKEN_TTL after the sign-in, however often it is refreshed.
	 * @param client the client
	 * @param user the user
	 * @param scope the validated scope
	 * @param token the access token
	 * @param since the start of the session in milliseconds
	 * @return the refresh token value
	 */
	private static String refreshToken(RelyingParty.Type client, User.Type user, String scope, String token, long since)
	{
		String refreshToken = Manager.of(Security.class).randomHash();
		Common.Refresh.put(refreshToken, Data.map()
			.put("client", client.id())
			.put("user", user.id())
			.put("scope", scope)
			.put("token", token)
			.put("_time", since));
		return refreshToken;
	}
	
	/**
	 * Generates a JWT ID token
	 * @param client the client
	 * @param user the user
	 * @param nonce the nonce of the authorization, if any
	 * @param token the access token issued with it, for its at_hash
	 * @return the jwt
	 */
	private static String generateIdToken(RelyingParty.Type client, User.Type user, String nonce, String token) throws Exception
	{
		Common.SigningKey key = Common.signingKey();
		if( key == null ) throw new IllegalStateException("The signing key is not available");
		Signature signature = Signature.getInstance("SHA256withRSA");
		signature.initSign(key.privateKey);
		
		Data id_token = Data.map()
			.put("iss", Common.OP_ISSUER_URL)
			.put("sub", user.id())
			.put("aud", client.clientId())
			.put("exp", System.currentTimeMillis()/1000 + Common.OP_ID_TOKEN_TTL)
			.put("iat", System.currentTimeMillis()/1000)
			.put("acr", "0")
			.put("name", user.displayName())
			.put("preferred_username", user.name());
		
		if( token != null && !token.isBlank() )
		{
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] hash = md.digest(token.getBytes(StandardCharsets.US_ASCII));
			id_token.put("at_hash", Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(hash, hash.length / 2)));
		}
		
		if( nonce != null && !nonce.isBlank() )
			id_token.put("nonce", nonce);
		
		String jwt = 
			  Base64.getUrlEncoder().withoutPadding().encodeToString(Data.map().put("alg", "RS256").put("kid", key.kid).put("typ", "JWT").toString().getBytes())
			+ "."
			+ Base64.getUrlEncoder().withoutPadding().encodeToString(id_token.toString().getBytes());
		
		signature.update(jwt.getBytes());
		
		jwt += "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
		return jwt;
	}
	
	/**
	 * Builds the redirect of an authorization error to the redirect uri of the client, in its query
	 * @param client the client
	 * @param error the error code
	 * @param description the error description
	 * @param state the state of the authorization, if any
	 * @return the redirect data
	 */
	private static Data redirectError(RelyingParty.Type client, String error, String description, String state)
	{
		String uri = client.redirectUri();
		
		if( uri.indexOf('?') > 0 )
		{
			if( !uri.endsWith("?") && !uri.endsWith("&") ) uri += "&";
		}
		else uri += "?";

		uri += "error=" + (error == null ? "server_error" : error) + "&error_description=" + java.net.URLEncoder.encode(description == null ? "" : description, StandardCharsets.ISO_8859_1);
		if( state != null && !state.isBlank() ) uri += "&state=" + java.net.URLEncoder.encode(state, StandardCharsets.ISO_8859_1);
		
		return Data.map()
			.put("isHttpResponse", true)
			.put("code", 302)
			.put("headers", Data.map().put("Location", uri));
	}
	
	/**
	 * Builds a redirect http response
	 * @param location the target location
	 * @return the redirect data
	 */
	private static Data redirectResponse(String location)
	{
		return Data.map()
			.put("isHttpResponse", true)
			.put("code", 302)
			.put("headers", Data.map().put("Location", location));
	}
	
	/** whether the user is a member of one of the groups the client allows */
	private static boolean member(RelyingParty.Type client, User.Type user)
	{
		for( Tuple<Entity, Data> group : client.relations("groups") )
			if( user.isMemberOf((Group.Type) group.a) ) return true;
		return false;
	}
	
	/**
	 * Ends the sign-in of a user the client allows, on its pending code: a trusted client, or scopes the user
	 * already consented to, are consented at once; otherwise the user is sent to the consent page.
	 * The consent step is given the pending code only, never a parameter of the caller.
	 */
	private static Data consented(RelyingParty.Type client, String code, String scope, User.Type user, Message request)
	{
		if( client.trusted() || Common.Consent.covers(user.id(), client.id(), scope) )
		{
			try { return ((consent_) consent).automatic(code, user, request); }
			catch(HttpException e) { throw e; }
			catch(Exception ex) { throw new RuntimeException(ex); }
		}
		else
			return redirectResponse(Common.OP_ISSUER_URL + "/oauth/ui/consent?code=" + code);
	}
	
	// =============================
	//
	// .well-known Endpoint
	// 
	// =============================
	
	private static final Endpoint.Rest.Type wellknown = new Endpoint.Rest() { }
		.template()
		.summary("Provides OpenID Connect Provider metadata.")
		.description("Provides OpenID Connect Provider metadata.")
		.create()
		.<Endpoint.Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			return Data.map()
				// URL using the https scheme with no query or fragment components that the OP asserts as its Issuer Identifier.
				.put("issuer", Common.OP_ISSUER_URL)
				// URL of the OP's OAuth 2.0 Authorization Endpoint
				.put("authorization_endpoint", Common.OP_ISSUER_URL + "/oauth/authorize")
				// URL of the OP's OAuth 2.0 Token Endpoint
				.put("token_endpoint", Common.OP_ISSUER_URL + "/oauth/token") 
				// URL of the OP's UserInfo Endpoint
				.put("userinfo_endpoint", Common.OP_ISSUER_URL + "/oauth/userinfo") 
				// not official but wildly supported: URL of the OP's Token Revocation Endpoint
				.put("revocation_endpoint", Common.OP_ISSUER_URL + "/oauth/revoke")
				// URL of the OP's JWK Set document, which MUST use the https scheme
				.put("jwks_uri", Common.OP_ISSUER_URL + "/oauth/jwks")
				// JSON array containing a list of the OAuth 2.0 scope values that this server supports
				.put("scopes_supported", Data.list().add("openid")) 
				// JSON array containing a list of the OAuth 2.0 response_type values that this OP supports
				.put("response_types_supported", Data.list().add("code"))
				// JSON array containing a list of the OAuth 2.0 response_mode values that this OP supports
				.put("response_modes_supported", Data.list().add("query"))
				// JSON array containing a list of the OAuth 2.0 Grant Type values that this OP supports
				.put("grant_types_supported", Data.list().add("authorization_code").add("refresh_token").add("password").add("client_credentials"))
				// JSON array containing a list of the Authentication Context Class References that this OP supports
				.put("acr_values_supported", Data.list().add("0"))
				// JSON array containing a list of the Subject Identifier types that this OP supports
				.put("subject_types_supported", Data.list().add("public"))
				// JSON array containing a list of the JWS signing algorithms (alg values) supported by the OP for the ID Token to encode the Claims in a JWT
				.put("id_token_signing_alg_values_supported", Data.list().add("RS256"))
				// 	JSON array containing a list of Client Authentication methods supported by this Token Endpoint
				.put("token_endpoint_auth_methods_supported", Data.list().add("client_secret_post"))
				// JSON array containing a list of the PKCE code challenge methods supported by this authorization server
				.put("code_challenge_methods_supported", Data.list().add("S256").add("plain"))
				// JSON array containing a list of the Claim Names of the Claims that the OpenID Provider MAY be able to supply values for
				.put("claims_supported", Data.list().add("name").add("preferred_username"))
				;
		})
		.url("/.well-known/openid-configuration")
		.method("GET")
		;
	
	private static final Endpoint.Rest.Type jwks = new Endpoint.Rest() { }
		.template()
		.summary("Provides the Json Web Key Set (JWK Set) used by this OP.")
		.description("Provides the Json Web Key Set (JWK Set) used by this OP.")
		.create()
		.<Endpoint.Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			Common.SigningKey key = Common.signingKey();
			if( key == null ) return Data.map().put("keys", Data.list());
			return Data.map().put("keys", Data.list().add(Data.map()
				.put("kty", "RSA")
				.put("use", "sig")
				.put("alg", "RS256")
				.put("kid", key.kid)
				.put("n", Common.jwk(key.publicKey.getModulus()))
				.put("e", Common.jwk(key.publicKey.getPublicExponent()))
				));
		})
		.url("/oauth/jwks")
		.method("GET")
		;
	
	private static final Endpoint.Rest.Type rotate = new Endpoint.Rest() { }
		.template()
		.summary("Rotate the signing key of this OP.")
		.description("Replaces the key this OP signs its id tokens with by a new one, uses it at once and returns its key id: in "
			+ "the vault when the system manages the key, in the key file when the configuration names one. The previous key is "
			+ "gone at once: an id token it signed no longer verifies, and a client that cached the key set is expected to fetch it "
			+ "again when it meets the new key id. When the key file cannot be replaced, the request fails and the key is unchanged.")
		.create()
		.<Endpoint.Rest.Type>cast()
		.process((params, user) ->
		{
			String kid = Common.rotate().kid;
			Manager.of(Logger.class).audit(Security.class, "The OIDC OP signing key was rotated by {}, new key id {}", user.name(), kid);
			return Data.map().put("kid", kid);
		})
		.url("/api/admin/oidc/key/rotate")
		.method("POST")
		;
	
	// =============================
	//
	// UI Login and Consent Endpoints
	// 
	// =============================
	
	private static class login_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			// a step of the sign-in reads its code, checks it and writes it back: one step at a time per code
			synchronized( Common.lock(params.asString("code")) ) { return step(params, user, request); }
		}
		
		private Data step(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			String code = params.asString("code");
			if( code.isBlank() )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Missing code"));
			
			Data data = Common.Code.get(code);
			if( data == null )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(data.asString("client"));
			if( c == null )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "Invalid client"));
			}
			
			// a code is signed in once: a second login is refused and ends the code
			if( Common.Code.signedIn(data) || !data.isEmpty("mfa_user") )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			}
			
			if( !params.isMap("credentials") )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid credentials"));
			}

			user = User.ANONYMOUS;

			if( !params.get("credentials").isEmpty("signin_token") )
			{
				Token t = Manager.of(Security.class).authenticate(params.get("credentials").asString("signin_token"), false);
				if( t == null || t.user() == User.ANONYMOUS || !t.inScope("signin") )
				{
					Common.Code.remove(code);
					return redirectError(c, "access_denied", "Invalid signin token", data.asString("state"));
				}
				data.put("signin_token", t.value());
				user = t.user();
				// a locked user is refused like invalid credentials, whichever way it signs in
				if( user != null && Manager.of(Security.class).isLocked(user.id()) )
				{
					Manager.of(Logger.class).audit(Security.class, "Authentication refused for {}: account locked", user.name());
					user = User.ANONYMOUS;
				}
				if( user == null ) user = User.ANONYMOUS;
			}
			else
				user = Manager.of(Security.class).authenticate(Registry.of(Provider.class).get(params.asString("provider")), params.get("credentials"));

			if( user == null || user == User.ANONYMOUS )
			{
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "Invalid credentials", data.asString("state"));
			}

			if( !member(c, user) )
			{
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "Missing group membership", data.asString("state"));
			}
			
			if( Multifactor.required(user) )
			{
				data.put("mfa_user", user.id());
				Common.Code.put(code, data);
				
				return redirectResponse(Common.OP_ISSUER_URL + "/oauth/ui/mfa?code=" + code);
			}
			else
			{
				// no second factor: the sign-in is complete
				Manager.of(Security.class).recordSuccessfulAuthentication(user.id());
				data.put("user", user.id());
				if( !data.containsKey("signin_token") )
					data.put("signin_token", Manager.of(Security.class).generateToken(user, Common.OP_ACCESS_TOKEN_TTL * 1000L, false, "signin").value());
				Common.Code.put(code, data);
				
				return consented(c, code, data.asString("scope"), user, request);
			}
		}
	}
	
	private static final Endpoint.Rest.Type login = new Endpoint.Rest() { }
		.target(login_.class)
		.creator(login_::new)
		.template()
		.summary("Handles OAuth login.")
		.description("Manages the OAuth login flow. Returns a redirection (code 302) to proceed with OAuth login.")
		.add(new Parameter("code")
			.summary("The authorization code")
			.description("The authorization code that was obtained from the authorize flow.")
			.optional(false)
			.min(1)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("provider")
			.summary("The provider id")
			.description("The id of the security provider that shall authenticate the user.")
			.optional(true)
			.min(1)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("credentials")
			.summary("The login credentials")
			.description("The login credentials must be a JSON array.")
			.optional(false)
			.rule(Parameter.Rule.JSON_MAP)
			.format(Parameter.Format.JSON))
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/login")
		.method("POST")
		;
		
	private static class mfa_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			// a step of the sign-in reads its code, checks it and writes it back: one step at a time per code
			synchronized( Common.lock(params.asString("code")) ) { return step(params, user, request); }
		}
		
		private Data step(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			String code = params.asString("code");
			if( code.isBlank() )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Missing code"));
			
			Data data = Common.Code.get(code);
			if( data == null )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(data.asString("client"));
			if( c == null )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "Invalid client"));
			}
			
			// a code is signed in once: a code already signed in or consented is refused and ends
			if( Common.Code.signedIn(data) )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			}
			
			user = Registry.of(User.class).get(data.asString("mfa_user"));
			if( user == null )
			{
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "Tampered", data.asString("state"));
			}

			// the lock, the failure and the success of the whole sign-in are applied by the confirmation
			if( !Manager.of(Security.class).confirm(user, params.get("mfa")) )
			{
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "Unauthorized", data.asString("state"));
			}
			else
			{
				// second factor success -> redirect to consent
				data.put("user", user.id());
				if( !data.containsKey("signin_token") )
					data.put("signin_token", Manager.of(Security.class).generateToken(user, Common.OP_ACCESS_TOKEN_TTL * 1000L, false, "signin").value());
				Common.Code.put(code, data);
				
				return consented(c, code, data.asString("scope"), user, request);
			}
		}
	}
		
	private static final Endpoint.Rest.Type mfa = new Endpoint.Rest() { }
		.target(mfa_.class)
		.creator(mfa_::new)
		.template()
		.summary("Handles the second factor verification.")
		.description("Checks the second factor proof of the user signing in and redirects to the consent page when it succeeds.")
		.add(new Parameter("code")
			.summary("The authorization code")
			.description("The authorization code that was obtained from the authorize flow.")
			.optional(false)
			.min(1)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user that initiated the login, a map such as {\"code\": \"123456\"} for its current code.")
			.optional(false)
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.max(4096))
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/mfa")
		.method("POST")
		;

	private static class consent_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request) throws Exception
		{
			// a step of the sign-in reads its code, checks it and writes it back: one step at a time per code
			synchronized( Common.lock(params.asString("code")) ) { return step(params, user, request, true); }
		}
		
		/**
		 * Consents a pending code the user is not asked about: a trusted client, or scopes already consented to
		 */
		private Data automatic(String code, User.Type user, Message request) throws Exception
		{
			synchronized( Common.lock(code) ) { return step(Data.map().put("code", code).put("granted", true), user, request, false); }
		}
		
		/**
		 * The consent step; only the answer the user gave on the consent page is logged
		 */
		private Data step(Data params, User.Type user, Message request, boolean answered) throws Exception
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			String code = params.asString("code");
			if (code.isBlank())
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Missing code"));
			
			// a code is consented once
			Data data = Common.Code.get(code);
			if (data == null || data.asBool("consented"))
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(data.asString("client"));
			if( c == null )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "Invalid client"));
			}
			
			if( !params.asBool("granted") ) // rejected consent
			{
				if( answered )
				{
					User.Type refusing = Registry.of(User.class).get(data.asString("user"));
					Manager.of(Logger.class).audit(Security.class, "Consent to {} refused by {}", c.id(), refusing == null ? data.asString("user") : refusing.name());
				}
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "No consent", data.asString("state"));
			}
			
			user = Registry.of(User.class).get(data.asString("user"));
			if( user == null )
			{
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "Tampered", data.asString("state"));
			}
			
			if( user == User.ANONYMOUS )
			{
				Common.Code.remove(code);
				return redirectError(c, "access_denied", "Unauthorized", data.asString("state"));
			}
			
			// =============== 
			// USER CONSENT IS OK
			
			// save consent, for the scopes asked
			Common.Consent.grant(user.id(), data.asString("client"), data.asString("scope"));
			if( answered )
				Manager.of(Logger.class).audit(Security.class, "Consent to {} for scopes {} granted by {}", c.id(), data.asString("scope"), user.name());
			
			// only a consented code is exchanged at the token endpoint
			data.put("consented", true);
			Common.Code.put(code, data);
			
			String uri = c.redirectUri();
			
			if( uri.indexOf('?') > 0 )
			{
				if( !uri.endsWith("?") && !uri.endsWith("&") ) uri += "&";
			}
			else uri += "?";
			
			if( !data.isEmpty("state") )
				uri += "state=" + java.net.URLEncoder.encode(data.asString("state"), StandardCharsets.ISO_8859_1) + "&";
			
			uri += (uri.endsWith("&") || uri.endsWith("?") ? "" : "&" )
				+ "code=" + code;
			
			return redirectResponse(uri);
		}
	}
	
	private static final Endpoint.Rest.Type consent = new Endpoint.Rest() { }
		.target(consent_.class)
		.creator(consent_::new)
		.template()
		.summary("Handles OAuth consent.")
		.description("Manages the consent step in OAuth flow. Internally uses the parameters: 'code' (mandatory) and 'state' (mandatory). Redirects users based on their consent. Returns a redirection (code 302) to proceed with OAuth consent.")
		.add(new Parameter("code")
			.summary("The authorization code")
			.description("The authorization code that was obtained from the authorize flow.")
			.optional(false)
			.min(1)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("granted")
			.summary("The user consent")
			.description("The user consent to proceed.")
			.optional(false)
			.rule(Parameter.Rule.BOOLEAN)
			.format(Parameter.Format.BOOLEAN))
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/consent")
		.method("POST")
		;
	
	// =============================
	//
	// UserInfo & CodeInfo Endpoints & Session endpoint
	// 
	// =============================
		
	private static class codeinfo_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			// the sign-in token is read and removed from the code in one step
			synchronized( Common.lock(params.asString("code")) ) { return step(params, user, request); }
		}
		
		private Data step(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			String code = params.asString("code");
			if( code.isBlank() )
				throw new HttpException(422, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			
			Data data = Common.Code.get(code);
			if( data == null ) throw new HttpException(422, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(data.asString("client"));
			if( c == null )
			{
				Common.Code.remove(code);
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "Invalid client"));
			}
			
			user = Registry.of(User.class).get(data.asString("user"));
			if( user == null )
			{
				Common.Code.remove(code);
				throw new HttpException(403, Data.map().put("error", "access_denied").put("error_description", "Tampered"));
			}
			
			Data info = Data.map()
				.put("name", c.name())
				.put("scope", data.get("scope"))
				.put("epoch", data.get("_time"))
				.put("ttl", Common.OP_AUTH_CODE_TTL*1000);
			
			// the details of the user are told to the consent page that follows the sign-in, until the consent: the code
			// is then in the hands of the client. The sign-in token is told once, for the login page to offer the account
			if( params.asBool("verbose") && Common.Code.signedIn(data) && !data.asBool("consented") )
			{
				info.put("user_id", user.id()).put("user_name", user.displayName()).put("user_login", user.name());
				if( data.containsKey("signin_token") )
				{
					info.put("signin_token", data.get("signin_token"));
					data.remove("signin_token");
					Common.Code.put(code, data);
				}
			}
			
			return info;
		}
	}
		
	private static final Endpoint.Rest.Type codeinfo = new Endpoint.Rest() { }
		.target(codeinfo_.class)
		.creator(codeinfo_::new)
		.template()
		.summary("Provides OAuth client information.")
		.description("Returns information about the OAuth client and the scope for a given 'code' parameter. Returns a JSON object containing client name and scope (code 200).")
		.add(new Parameter("code")
			.summary("The authorization code")
			.description("The authorization code that was obtained from the authorize flow.")
			.optional(false)
			.min(1)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("verbose")
			.summary("Request more output")
			.description("When set to true, this method also returns the user that signed in, until the consent, and its sign-in token the first time.")
			.optional(true)
			.rule(Parameter.Rule.BOOLEAN)
			.format(Parameter.Format.BOOLEAN))
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/codeinfo")
		.method("GET")
		;
	
	private static class userinfo_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( user == User.ANONYMOUS )
				throw new HttpException(401);
			
			return Data.map()
				.put("sub", user.id())
				.put("name", user.displayName())
				.put("preferred_username", user.name())
				;
		}
	}
	
	private static Template<? extends Endpoint.Type> userinfo_ = new Endpoint.Rest() { }
		.target(userinfo_.class)
		.creator(userinfo_::new)
		.template()
		.summary("Returns Claims about the authenticated End-User.")
		.description("The UserInfo Endpoint is an OAuth 2.0 Protected Resource that returns Claims about the authenticated End-User. To obtain the requested Claims about the End-User, the Client makes a request to the UserInfo Endpoint using an Access Token obtained through OpenID Connect Authentication. These Claims are normally represented by a JSON object that contains a collection of name and value pairs for the Claims.")
		;
			
	private static final Endpoint.Rest.Type userinfo_get = userinfo_
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/userinfo")
		.method("GET")
		;
	
	private static final Endpoint.Rest.Type userinfo_post = userinfo_
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/userinfo")
		.method("POST")
		;
	
	private static class session_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			Token t = Manager.of(Security.class).authenticate(params.asString("signin_token"), false);
			if( t == null || t.user() == null || t.user() == User.ANONYMOUS || !t.inScope("signin") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid sign in token."));
			
			return Data.map()
				.put("id", t.user().id())
				.put("name", t.user().displayName())
				.put("expire", t.notAfter())
				;
		}
	}
		
	private static final Endpoint.Rest.Type session = new Endpoint.Rest() { }
		.target(session_.class)
		.creator(session_::new)
		.template()
		.summary("Provides client session information.")
		.description("Returns information about the client using the provided th session sign-in only token.")
		.add(new Parameter("signin_token")
			.summary("The signin token")
			.description("The signin token.")
			.optional(false)
			.min(1)
			.format(Parameter.Format.TEXT))
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oauth/session")
		.method("POST")
		;
	
	// =============================
	//
	// Authorization Endpoint
	// 
	// =============================
	
	private static class authorize_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( Common.Code.count() > Common.OP_AUTH_CODE_MAX )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Too many pending requests (" + Common.Code.count() + ")"));

			RelyingParty.Type c = Registry.of(RelyingParty.class).get(params.asString("client_id"));
			if( c == null )
				throw new HttpException(422, Data.map().put("error", "invalid_request").put("error_description", "Invalid relying party client_id"));
			
			// a redirect_uri that is not the registered one is never redirected to, nor is any error of this request
			// (RFC 6749 sec. 4.1.2.1); the one the client sent, if any, is kept for the check at the token endpoint
			String redirectUri = params.asString("redirect_uri");
			if( !redirectUri.isBlank() && !redirectUri.equals(c.redirectUri()) )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid redirect_uri"));
			
			String response_type = params.asString("response_type");
			
			// no token is sent through the browser: only the authorization code flow is offered, the implicit and
			// hybrid flows are not, as the OAuth 2.0 Security Best Current Practice (RFC 9700) recommends. A client
			// gets its tokens, the id_token included, from the code at the token endpoint
			if( !response_type.equals("code") )
				return redirectError(c, "unsupported_response_type", "Invalid response_type", params.asString("state"));
			
			// a missing method is plain, any other than S256 or plain is refused here (RFC 7636 sec. 4.4.1)
			String method = params.asString("code_challenge_method");
			if( !method.isEmpty() && !method.equals("plain") && !method.equals("S256") )
				return redirectError(c, "invalid_request", "Unsupported code_challenge_method", params.asString("state"));
			
			// a user already signed in is checked like at the login: no code for a user the client groups do not allow
			if( user != User.ANONYMOUS && !member(c, user) )
				return redirectError(c, "access_denied", "Missing group membership", params.asString("state"));
			
			String code = Manager.of(Security.class).randomHash();
			
			Common.Code.put(code, Data.map()
				.put("scope", params.get("scope"))
				.put("client", c.id())
				.put("state", params.get("state"))
				.put("user", user.id())
				.put("response_type", response_type)
				.put("_time", System.currentTimeMillis())
				.put("nonce", params.asString("nonce"))
				.put("code_challenge", params.get("code_challenge"))
				.put("code_challenge_method", params.get("code_challenge_method"))
				.put("redirect_uri", redirectUri)
				);
			
			if( user == User.ANONYMOUS )
				return redirectResponse(Common.OP_ISSUER_URL + "/oauth/ui/login?code=" + code);
			else
				return consented(c, code, params.asString("scope"), user, request);
		}
	}
	
	private static Template<? extends Endpoint.Type> authorize_ = new Endpoint.Rest() { }
		.target(authorize_.class)
		.creator(authorize_::new)
		.template()
	    .summary("OAuth authorization endpoint.")
	    .description("Handles OAuth 2.0 authorization requests based on the 'response_type', 'client_id', 'redirect_uri', 'scope', 'state', 'code_challenge', and 'code_challenge_method' parameters. The endpoint redirects with a code (code 302).")
	    .add(new Parameter("response_type")
            .summary("The requested response type.")
            .description("The only supported value is 'code': another one is redirected to the client with the unsupported_response_type error.")
            .optional(false)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("client_id")
            .summary("The client id")
            .description("The client id that identifies the identity provider.")
            .optional(false)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("redirect_uri")
            .summary("The redirect uri")
            .description("The redirect uri that matches the client id for verification.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("scope")
            .summary("The scope")
            .description("The scope of the requested grants.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("state")
            .summary("The internal client-side state.")
            .description("The internal client-side state.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("nonce")
            .summary("The ID Token nonce.")
            .description("The ID Token nonce.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("code_challenge")
            .summary("The code challenge")
            .description("If the identity provider requires it, the code challenge.")
            .optional(true).min(43).max(128)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("code_challenge_method")
            .summary("The code challenge method")
            .description("If the identity provider requires it, the code challenge method: 'S256' or 'plain' (default).")
            .optional(true).defaultValue("plain")
            .format(Parameter.Format.TEXT))
	    ;
		
	private static final Endpoint.Rest.Type authorize_get = authorize_
		.create()
	    .<Endpoint.Rest.Type>cast()
	    .error(Common::protocolError)
	    .url("/oauth/authorize")
	    .method("GET")
	    ;
		
	private static final Endpoint.Rest.Type authorize_post = authorize_
	    .create()
	    .<Endpoint.Rest.Type>cast()
	    .error(Common::protocolError)
	    .url("/oauth/authorize")
	    .method("POST")
	    ;
	
	// =============================
	//
	// Token Endpoint
	// 
	// =============================
	
	private static class token_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request) throws Exception
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( params.asString("grant_type").equals("authorization_code") )
				return authorization_code(params, user, request);
			else if( params.asString("grant_type").equals("password") )
				return password(params, user, request);
			else if( params.asString("grant_type").equals("client_credentials") )
				return client_credentials(params, user, request);
			else if( params.asString("grant_type").equals("refresh_token") )
				return refresh_token(params, user, request);
			else
				throw new HttpException(400, Data.map().put("error", "unsupported_grant_type").put("error_description", "Unsupported grant_type"));
		}
	
		/**
		 * 4.1.3.  Access Token Request
		 * with PKCE : https://www.rfc-editor.org/rfc/rfc7636#section-4.6
		 */
		public Data authorization_code(Data params, User.Type user, Message request) throws Exception
		{
			String code = params.asString("code");
			String redirectUri = params.asString("redirect_uri");
			String codeVerifier = params.asString("code_verifier");
			
			if( code.isBlank() ) throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A1"));
			Data data = Common.Code.remove(code);
			if( data == null ) throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A2"));
			
			if( User.ANONYMOUS.id().equals(data.asString("user")) || !data.asBool("consented") )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A3"));
			
			if( !params.isEmpty("client_id") && !params.asString("client_id").equals(data.asString("client")) )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A4"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(data.asString("client"));
			if( c == null || (!redirectUri.isBlank() && !redirectUri.equals(c.redirectUri())) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "A5"));
			
			// a redirect_uri sent with the authorization is required here, identical (RFC 6749 sec. 4.1.3)
			if( !data.isEmpty("redirect_uri") && !redirectUri.equals(data.asString("redirect_uri")) )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A11"));
			
			if( !data.isEmpty("code_challenge") || !codeVerifier.isBlank() )
			{
				// a missing method is plain (RFC 7636 sec. 4.3)
				String method = data.asString("code_challenge_method");
				if( method.isEmpty() ) method = "plain";
				if( !method.equals("plain") && !method.equals("S256") )
					throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A8"));
				if( !Common.verifyPkce(method, codeVerifier, data.asString("code_challenge")) )
					throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", method.equals("plain") ? "A6" : "A7"));
			}
			
			// prevent timing side-channel attack
			if( c == null || params.isEmpty("client_secret") || !MessageDigest.isEqual(params.asString("client_secret").getBytes(), c.clientSecret().getBytes()) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "A9"));
			
			user = Registry.of(User.class).get(data.asString("user"));
			if( user == null )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "A10"));
			
			// validate the actual scope
			String scope = validateScope(c, data.asString("scope"), user);

			long since = System.currentTimeMillis();
			long validity = validity(since);
			long expire_in = validity / 1000L;
			String token = accessToken(c, user, scope, validity);
			String refreshToken = refreshToken(c, user, scope, token, since);
			
			Data response = Data.map()
				.put("access_token", token)
				.put("token_type", "bearer")
				.put("expires_in", expire_in)
				.put("refresh_token", refreshToken)
				.put("scope", scope)
				;
			
			if( Arrays.asList(Common.scopes(data.asString("scope"))).contains("openid") )
			{
				// the granted scope tells that the openid scope was honoured: it is not a role, so not a scope of the access token
				response.put("id_token", generateIdToken(c, user, data.asString("nonce"), token));
				response.put("scope", "openid " + scope);
			}
			
			return response;
		}
	
		/**
		 * 4.3.  Resource Owner Password Credentials Grant
		 */
		public Data password(Data params, User.Type user, Message request)
		{
			String username = params.asString("username");
			String password = params.asString("password");
			String scope = params.asString("scope");
			
			if( params.isEmpty("client_id") || params.isEmpty("client_secret") )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "P1"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(params.asString("client_id"));
			// prevent timing side-channel attack
			if( c == null || !MessageDigest.isEqual(c.clientSecret().getBytes(), params.asString("client_secret").getBytes()) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "P2"));
			
			if( !c.allowPasswordGrant() )
				throw new HttpException(400, Data.map().put("error", "unauthorized_client").put("error_description", "P3"));
			
			if( username.isBlank() || password.isBlank() )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "P4"));

			// a password grant cannot ask for a second factor: a user that has one is refused like invalid credentials,
			// and no success is recorded for it
			user = Manager.of(Security.class).authenticate(params);
			if( user == null || user == User.ANONYMOUS || Multifactor.required(user) )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "P5"));

			Manager.of(Security.class).recordSuccessfulAuthentication(user.id());

			// validate the actual scope
			scope = validateScope(c, scope, user);
			
			long since = System.currentTimeMillis();
			long validity = validity(since);
			long expire_in = validity / 1000L;
			String token = accessToken(c, user, scope, validity);
			String refreshToken = refreshToken(c, user, scope, token, since);
			
			return Data.map()
				.put("access_token", token)
				.put("token_type", "bearer")
				.put("expires_in", expire_in)
				.put("refresh_token", refreshToken)
				.put("scope", scope)
				;
		}
	
		/**
		 * 4.4.  Client Credentials Grant
		 */
		public Data client_credentials(Data params, User.Type user, Message request)
		{
			String scope = params.asString("scope");
			
			if( params.isEmpty("client_id") || params.isEmpty("client_secret") )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "C1"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(params.asString("client_id"));
			// prevent timing side-channel attack
			if( c == null || !MessageDigest.isEqual(c.clientSecret().getBytes(), params.asString("client_secret").getBytes()) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "C2"));
			
			if( !c.allowClientCredentialsGrant() )
				throw new HttpException(400, Data.map().put("error", "unauthorized_client").put("error_description", "C3"));
			
			user = c.user();
			if( user == null || user == User.ANONYMOUS )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "C4"));
			
			// validate the actual scope
			scope = validateScope(c, scope, user);
			
			long since = System.currentTimeMillis();
			long validity = validity(since);
			long expire_in = validity / 1000L;
			String token = accessToken(c, user, scope, validity);
			String refreshToken = refreshToken(c, user, scope, token, since);
			
			return Data.map()
				.put("access_token", token)
				.put("token_type", "bearer")
				.put("expires_in", expire_in)
				.put("refresh_token", refreshToken)
				.put("scope", scope)
				;
		}
	
		/**
		 * 6.  Refreshing an Access Token
		 */
		public Data refresh_token(Data params, User.Type user, Message request)
		{
			String refreshToken = params.asString("refresh_token");
			String scope = params.asString("scope");
			
			if( params.isEmpty("client_id") || params.isEmpty("client_secret") )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "R5"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(params.asString("client_id"));
			// prevent timing side-channel attack
			if( c == null || !MessageDigest.isEqual(c.clientSecret().getBytes(), params.asString("client_secret").getBytes()) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "R2"));
			
			// the refresh token is used up as soon as it is presented, and so is the access token of its grant:
			// one shown by another client has leaked, and the access token never outlives its session
			Data data = Common.Refresh.remove(refreshToken);
			if( data == null )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "R1"));
			Manager.of(Security.class).revokeToken(Manager.of(Security.class).authenticate(data.asString("token"), false));
			Common.Issued.remove(data.asString("token"));
			
			if( !c.id().equals(data.asString("client")) )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "R1"));
			
			// the session ends OP_REFRESH_TOKEN_TTL after the sign-in
			long since = data.asLong("_time");
			if( since + Common.OP_REFRESH_TOKEN_TTL * 1000L <= System.currentTimeMillis() )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "R6"));
			
			// any of the granted scope tokens, in any order (RFC 6749 sec. 6); openid comes with the id_token of the
			// code exchange, it is never a scope of a token; the base scopes of every token are always kept
			if( scope.isBlank() )
				scope = data.asString("scope");
			else
			{
				List<String> granted = Arrays.asList(Common.scopes(data.asString("scope")));
				Set<String> asked = new LinkedHashSet<String>(Arrays.asList(BASE_SCOPES));
				for( String s : Common.scopes(scope) )
				{
					if( s.equals("openid") ) continue;
					if( !granted.contains(s) )
						throw new HttpException(400, Data.map().put("error", "invalid_scope").put("error_description", "R3"));
					asked.add(s);
				}
				scope = String.join(" ", asked);
			}
			
			user = Registry.of(User.class).get(data.asString("user"));
			if( user == null )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "R4"));
			
			long validity = validity(since);
			long expire_in = validity / 1000L;
			String token = accessToken(c, user, scope, validity);
			String newRefreshToken = refreshToken(c, user, scope, token, since);
			
			return Data.map()
				.put("access_token", token)
				.put("token_type", "bearer")
				.put("expires_in", expire_in)
				.put("refresh_token", newRefreshToken)
				.put("scope", scope)
				;
		}
	}
	
	private static final Endpoint.Rest.Type token = new Endpoint.Rest() { }
		.target(token_.class)
		.creator(token_::new)
	    .template()
	    .summary("OAuth token endpoint.")
	    .description("Handles OAuth 2.0 token requests. The endpoint is responsible for issuing tokens based on the 'grant_type', 'client_id', and 'client_secret' parameters. Supported grant types include 'authorization_code', 'password', 'client_credentials', and 'refresh_token'. Returns a JSON object containing the access token (code 200), or an error if the request is invalid.")
	    .add(new Parameter("grant_type")
            .summary("The authorization grant type.")
            .description("Must be one of 'authorization_code', 'password', 'client_credentials', or 'refresh_token'.")
            .optional(false)
            .values("authorization_code", "password", "client_credentials", "refresh_token")
            .format(Parameter.Format.SELECT))
	    .add(new Parameter("client_id")
            .summary("The client id")
            .description("The client id that identifies the identity provider.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("client_secret")
            .summary("The client secret")
            .description("The client secret that matches the client_id.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("code")
            .summary("The code")
            .description("The code to use in the authorization_code grant type.")
            .optional(true)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("redirect_uri")
            .summary("The redirect uri")
            .description("The redirect_uri that matches the registered provider for verification in the authorization_code grant type. Required, identical, when the authorization request sent one.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("code_verifier")
            .summary("The code verifier")
            .description("The code verifier in the authorization_code grant type in case the code_challenge is activated for that provider.")
            .optional(true).min(43).max(128)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("username")
            .summary("The username")
            .description("The username in case of a password grant type.")
            .optional(true)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("password")
            .summary("The password")
            .description("The password in case of a password grant type.")
            .optional(true)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("scope")
            .summary("The scope")
            .description("The scope in case of a password, refresh_token or client_credentials grant type.")
            .optional(true)
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("refresh_token")
            .summary("The refresh token")
            .description("The refresh token to renew the associated token in case of a refresh_token grant type")
            .optional(true)
            .format(Parameter.Format.TEXT))
	    .create()
	    .<Endpoint.Rest.Type>cast()
	    .error(Common::protocolError)
	    .url("/oauth/token")
	    .method("POST")
	    ;
	
	// =============================
	//
	// Revoke Token Endpoint
	// 
	// =============================
		
	private static class revoke_ extends Endpoint.Rest.Type
	{
		/**
		 * 2.  Token Revocation
		 * https://www.rfc-editor.org/rfc/rfc7009
		 */
		public Data process(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( params.isEmpty("client_id") || params.isEmpty("client_secret") )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "X1"));
			
			RelyingParty.Type c = Registry.of(RelyingParty.class).get(params.asString("client_id"));
			// prevent timing side-channel attack
			if( c == null || !MessageDigest.isEqual(c.clientSecret().getBytes(), params.asString("client_secret").getBytes()) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "X2"));
			
			String token = params.asString("token");
			
			// a client revokes only the tokens issued to it: any other token is answered the same and left alone
			
			// first try refresh token, which also ends the access token of the same grant
			Data refreshState = Common.Refresh.get(token);
			if( refreshState != null && c.id().equals(refreshState.asString("client")) )
			{
				Common.Refresh.remove(token);
				token = refreshState.asString("token");
			}
			
			// second try regular token
			if( c.id().equals(Common.Issued.client(token)) )
			{
				Manager.of(Security.class).revokeToken(Manager.of(Security.class).authenticate(token, false));
				Common.Issued.remove(token);
			}
			
			throw new HttpException(200);
		}
	}
	
	private static final Endpoint.Rest.Type revoke = new Endpoint.Rest() {}
		.target(revoke_.class)
		.creator(revoke_::new)
	    .template()
	    .summary("OAuth token revocation endpoint.")
	    .description("Handles OAuth 2.0 token revocation. This endpoint allows the client to revoke the tokens issued to it: revoking a refresh token also revokes the access token of the same grant. The client_id and client_secret must match, and the token to be revoked is provided in the request. Returns an empty response (code 200), also for a token that is unknown or was not issued to the client (it is left alone), or an error (code 400) if the client is not authenticated.")
	    .add(new Parameter("client_id")
            .summary("The client_id")
            .description("The client_id that identifies the author of the token.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("client_secret")
            .summary("The client_secret")
            .description("The client_secret that matches the client_id.")
            .optional(true).defaultValue("")
            .format(Parameter.Format.TEXT))
	    .add(new Parameter("token")
            .summary("The token")
            .description("The token to revoke.")
            .optional(false)
            .format(Parameter.Format.TEXT))
	    .create()
	    .<Endpoint.Rest.Type>cast()
	    .error(Common::protocolError)
	    .url("/oauth/revoke")
	    .method("POST")
	    ;
	    
	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
}
