package aeonics.oidc.rp;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;

import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.oidc.Common;
import aeonics.oidc.op.OidcProvider;
import aeonics.template.Parameter;
import aeonics.util.Http;
import aeonics.util.Json;
import aeonics.util.StringUtils;
import aeonics.data.Data;

@SuppressWarnings("unused")
public class Endpoints 
{
	private Endpoints() { /* no instances */ }
	
	/**
	 * Builds a redirect http error response
	 * @param location the target location
	 * @return the redirect data
	 */
	private static Data redirectError(String error, String description)
	{
		return Data.map()
			.put("isHttpResponse", true)
			.put("code", 302)
			.put("headers", Data.map().put("Location",
				Common.OP_ISSUER_URL + "/oauth/ui/error" +
				"?error=" + (error == null ? "server_error" : error) +
				"&error_description=" + java.net.URLEncoder.encode(description == null ? "" : description, StandardCharsets.ISO_8859_1)));
	}

	/**
	 * Builds a plain 302 redirect to the given location.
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

	/**
	 * Delivers a one-time code to the redirect_uri of the PKCE app of a sign-in: the code keeps the given entry, with the
	 * app and PKCE challenge of the sign-in, until the app redeems it at /oidc/token
	 * @param relayState the sign-in state
	 * @param entry what the code gives: the token of a sign-in, or the claims of a link
	 * @return the redirect data
	 */
	private static Data redirectAppCode(Data relayState, Data entry)
	{
		String appCode = Manager.of(Security.class).randomHash();
		Common.AppCode.put(appCode, entry
			.put("client", relayState.asString("app_client"))
			.put("redirect_uri", relayState.asString("app_redirect"))
			.put("code_challenge", relayState.asString("code_challenge"))
			.put("code_challenge_method", relayState.asString("code_challenge_method"))
			.put("_time", System.currentTimeMillis()));

		String redirect = relayState.asString("app_redirect");
		String location = redirect
			+ (redirect.indexOf('?') < 0 ? "?" : "&")
			+ "code=" + appCode;
		if( !relayState.isEmpty("app_state") )
			location += "&state=" + URLEncoder.encode(relayState.asString("app_state"), StandardCharsets.UTF_8);
		return redirectResponse(location);
	}
	
	/**
	 * Surfaces an error back to the initiating app once the relay state is recovered: an OAuth-style error on its
	 * registered redirect_uri.
	 * @param relayState the recovered relay state
	 * @param error the error code to surface
	 * @return the redirect data
	 */
	private static Data redirectClientError(Data relayState, String error)
	{
		String redirect = relayState.asString("app_redirect");
		String location = redirect
			+ (redirect.indexOf('?') < 0 ? "?" : "&")
			+ "error=" + URLEncoder.encode(error == null ? "server_error" : error, StandardCharsets.UTF_8);
		if( !relayState.isEmpty("app_state") )
			location += "&state=" + URLEncoder.encode(relayState.asString("app_state"), StandardCharsets.UTF_8);
		return redirectResponse(location);
	}

	/**
	 * Checks the input jwt and returns the decoded payload
	 * @param jwt
	 * @return
	 */
	private static Data checkJwt(OidcProvider.Type provider, String jwt) throws Exception
	{
		String[] parts = StringUtils.split(jwt, ".");
		if( parts.length != 3 ) throw new RuntimeException("Invalid JWT");
		
		int sigoffset = jwt.lastIndexOf('.');
		Data header = Json.decode(new String(Base64.getUrlDecoder().decode(parts[0].getBytes()), StandardCharsets.UTF_8));
		
		if( !header.asString("alg").equals("RS256") ) throw new RuntimeException("Unsupported JWT alg : " + header.asString("alg"));
		Data payload = Json.decode(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
		
		// a token that names the platform issuer is verified with the platform key only: the issuer and the keys of a
		// provider both come from its own discovery document, so any provider could otherwise claim to be the platform
		PublicKey key;
		if( Common.OP_ISSUER_URL.equals(payload.asString("iss")) )
		{
			Common.SigningKey platform = Common.signingKey();
			if( platform == null ) throw new SecurityException("The platform key is not available");
			key = platform.publicKey;
		}
		else
			key = provider.publicKey(header.asString("kid"));
		
		Signature signature = Signature.getInstance("SHA256withRSA");
		signature.initVerify(key);
		signature.update(jwt.getBytes(), 0, sigoffset);
		
		byte[] sig = Base64.getUrlDecoder().decode(parts[2]);
		if( !signature.verify(sig) )
			throw new SecurityException("Invalid JWT signature");
		
		return payload;
	}
	
	private static class login_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			try
			{
				if( !request.metadata().asBool("tls") ) return redirectError("invalid_state", "Unsecure connection");
				
				String provider = params.asString("provider");
				
				if( provider == null || provider.isBlank() ) return redirectError("invalid_state", "Invalid security provider");
				
				Provider.Type p = Registry.of(Provider.class).get(provider);
				if( !(p instanceof OidcProvider.Type) ) return redirectError("invalid_state", "Incompatible security provider");
				
				if( Common.Code.count() > Manager.of(Config.class).get(Security.class, "oidc.op.auth_code.max").asInt() )return redirectError("server_error", "Too many pending requests (" + Common.Code.count() + ")");

				Data relayState = Data.map()
					.put("provider", provider)
					.put("_time", System.currentTimeMillis());
				
				// the token is delivered to a registered app only, through a one-time code it redeems with its PKCE verifier
				String challenge = params.asString("code_challenge");
				if( challenge == null || challenge.isBlank() ) return redirectError("invalid_request", "A code_challenge is required");
				Data app = Common.App.get(params.asString("client_id"));
				if( app == null ) return redirectError("invalid_request", "Unknown client_id");

				// a missing method is plain (RFC 7636 sec. 4.3)
				String method = params.asString("code_challenge_method");
				if( method == null || method.isBlank() ) method = "plain";
				if( !method.equals("S256") && !method.equals("plain") ) return redirectError("invalid_request", "Unsupported code_challenge_method");

				relayState
					.put("app_client", params.asString("client_id"))
					.put("app_redirect", app.asString("redirect_uri"))
					.put("app_scopes", app.get("scopes"))
					.put("code_challenge", challenge)
					.put("code_challenge_method", method)
					.put("app_state", params.asString("state"));
				
				// a link ticket, obtained by a signed-in user, binds this sign-in to that user instead of signing in: the
				// binding waits for the code to be redeemed by the session that asked for it
				String link = params.asString("link");
				if( !link.isBlank() )
				{
					Data ticket = link.startsWith(Common.LINK_TICKET_PREFIX) ? Common.Code.remove(link) : null;
					if( ticket == null || !ticket.asString("provider").equals(p.id())
						|| ticket.asLong("_time") + Common.OP_AUTH_CODE_TTL * 1000 < System.currentTimeMillis() )
						return redirectError("invalid_state", "Invalid or expired link ticket");
					relayState.put("link_user", ticket.asString("link_user")).put("link_token", ticket.asString("link_token"));
				}

				// the code and the id_token of the provider are bound to this sign-in: the PKCE verifier stays with the
				// sign-in and the provider only sees its S256 challenge, the nonce must come back in the id_token
				String verifier = Manager.of(Security.class).randomHash();
				String nonce = Manager.of(Security.class).randomHash();
				relayState.put("op_verifier", verifier).put("op_nonce", nonce);
				String opChallenge = Common.pkceChallenge(verifier);

				String state = "ae-" + Manager.of(Security.class).randomHash();
				Common.Code.put(state, relayState);
					
				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 302)
					.put("headers", Data.map().put("Location", 
						((OidcProvider.Type)p).autorizeUrl() + "?response_type=code" 
						+ "&client_id=" + java.net.URLEncoder.encode(((OidcProvider.Type)p).clientId(), StandardCharsets.UTF_8)
						+ "&redirect_uri=" + java.net.URLEncoder.encode(((OidcProvider.Type)p).redirectUri(), StandardCharsets.UTF_8)
						+ "&scope=" + java.net.URLEncoder.encode(((OidcProvider.Type)p).scopes(), StandardCharsets.UTF_8).replace("+", "%20")
						+ "&state=" + state
						+ "&nonce=" + nonce
						+ "&code_challenge=" + opChallenge
						+ "&code_challenge_method=S256"
						));
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).info(OidcProvider.class, e);
				return redirectError("server_error", e.getMessage());
			}
		}
	}
	
	private static final Endpoint.Rest.Type login = new Endpoint.Rest() { }
		.target(login_.class)
		.creator(login_::new)
		.template()
		.summary("Initiate OpenID login.")
		.description("Initiates the connection request to an external OpenID Provider. The flow uses PKCE: the resulting token is delivered, via a one-time code, to the redirect_uri registered for the given client_id, which redeems it at /oidc/token with its code verifier.")
		.add(new Parameter("provider")
			.summary("The OpenID provider")
			.description("The ID of the OpenID provider.")
			.optional(false)
			.rule(Parameter.Rule.ID)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("client_id")
			.summary("The app client id")
			.description("The id of the registered application that will receive the token.")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("code_challenge")
			.summary("The PKCE code challenge")
			.description("The PKCE code challenge of the application.")
			.optional(false).min(43).max(128)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("code_challenge_method")
			.summary("The PKCE code challenge method")
			.description("The PKCE code challenge method, 'S256' or 'plain' (default).")
			.optional(true).defaultValue("plain")
			.format(Parameter.Format.TEXT))
		.add(new Parameter("state")
			.summary("The app state")
			.description("Opaque value echoed back to the app redirect_uri for CSRF/correlation on the app side.")
			.optional(true).defaultValue("")
			.format(Parameter.Format.TEXT))
		.add(new Parameter("link")
			.summary("The link ticket")
			.description("A one-time ticket from /api/security/me/link: the sign-in is bound to the user that obtained it instead of signing in.")
			.optional(true).defaultValue("")
			.format(Parameter.Format.TEXT))
		.create()
		.<Endpoint.Rest.Type>cast()
		.error(Common::protocolError)
		.url("/oidc/login")
		.method("GET")
		;
	
	private static class response_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			try
			{
				if( !request.metadata().asBool("tls") ) return redirectError("invalid_state", "Unsecure connection");

				String state = params.asString("state");
				if( state == null || state.isBlank() ) return redirectError("invalid_state", "Invalid OIDC state");

				Data relayState = Common.Code.remove(state);
				if( relayState == null || relayState.isEmpty("app_client") ) return redirectError("invalid_state", "Missing or expired request");
				// a sign-in lasts as long as an authorization code
				if( relayState.asLong("_time") + Common.OP_AUTH_CODE_TTL * 1000L < System.currentTimeMillis() )
					return redirectError("invalid_state", "Missing or expired request");

				// instance-local app: a single leading-slash path is resolved against the local issuer
				String appRedirect = relayState.asString("app_redirect");
				if( appRedirect.startsWith("/") )
				{
					if( appRedirect.length() > 1 && (appRedirect.charAt(1) == '/' || appRedirect.charAt(1) == '\\') )
						return redirectError("invalid_request", "Invalid redirect_uri");
					relayState.put("app_redirect", Common.OP_ISSUER_URL + appRedirect);
				}

				if( !params.isEmpty("error") ) return redirectClientError(relayState, params.asString("error"));

				String code = params.asString("code");
				if( code == null || code.isBlank() ) return redirectClientError(relayState, "invalid_code");

				Provider.Type p = Registry.of(Provider.class).get(relayState.asString("provider"));
				if( !(p instanceof OidcProvider.Type) ) return redirectClientError(relayState, "invalid_state");
				OidcProvider.Type op = ((OidcProvider.Type)p);

				String tokenUrl = op.tokenUrl();
				Data response = null;

				try
				{
					response = Http.post(tokenUrl, Data.map()
						.put("grant_type", "authorization_code")
						.put("code", code)
						.put("redirect_uri", op.redirectUri())
						.put("client_id", op.clientId())
						.put("client_secret", op.clientSecret())
						.put("code_verifier", relayState.asString("op_verifier"))
						, null, "POST", 0, Common.isPlatformUrl(tokenUrl) ? Http.trustAll() : null);
				}
				catch(Http.Error e)
				{
					Data body = Json.decode(e.body);
					return redirectClientError(relayState, body.isMap() ? body.asString("error") : "server_error");
				}

				Data jwt = null;
				try { jwt = checkJwt(op, response.asString("id_token")); }
				catch(Exception e) { return redirectClientError(relayState, "invalid_token"); }
				
				// an id_token of another sign-in is refused
				if( relayState.isEmpty("op_nonce") || !MessageDigest.isEqual(relayState.asString("op_nonce").getBytes(StandardCharsets.US_ASCII),
					jwt.asString("nonce").getBytes(StandardCharsets.US_ASCII)) )
					return redirectClientError(relayState, "invalid_token");

				// the identity, group and attribute claims this provider reads may not all be embedded in the
				// id_token, so complete them from the userinfo endpoint before anything reads them
				Data claims = op.claims(jwt, response.asString("access_token"));

				// a link binds nothing yet: the verified claims wait with a one-time code, and the binding is made when the
				// session that asked for the link redeems it with its PKCE verifier and its token
				if( !relayState.isEmpty("link_user") )
				{
					return redirectAppCode(relayState, Data.map()
						.put("link_user", relayState.asString("link_user"))
						.put("link_token", relayState.asString("link_token"))
						.put("provider", op.id())
						.put("claims", claims));
				}
				
				// if we arrive here, it means the JWT from the relying party was successful
				// so we automatically join the response user to our provider; a sign-in whose login already names
				// another account is refused: its owner must link this provider from that account
				try { user = op.join(claims, null); }
				catch(IllegalStateException e) { return redirectClientError(relayState, "account_exists"); }
				catch(IllegalArgumentException e) { return redirectClientError(relayState, "invalid_token"); }
				if( user == null || user == User.ANONYMOUS ) return redirectClientError(relayState, "invalid_token");

				// a deactivated user is denied before any token is issued, regardless of a valid external login
				if( !user.active() ) return redirectClientError(relayState, "access_denied");

				// reconcile group memberships (and hence roles) and mapped attributes from the provider
				// config and the login claims
				op.provision(user, claims);

				// an app registered with its own scopes gets a token of these scopes, alongside the other tokens of the user
				// and as long as a sign-in token of the platform provider; any other app gets the platform access token of
				// a platform sign-in, or a token for the http api otherwise
				String token = null;
				Data scopes = relayState.get("app_scopes");
				if( scopes != null && scopes.isList() && !scopes.isEmpty() )
				{
					String[] names = new String[scopes.size()];
					for( int k = 0; k < names.length; k++ ) names[k] = scopes.get(k).asString();
					token = Manager.of(Security.class).generateToken(user, Common.OP_ACCESS_TOKEN_TTL * 1000L, false, names).value();
				}
				else if( jwt.asString("iss").equals(Common.OP_ISSUER_URL) )
				{
					// the access token of a platform sign-in is handed out only when it is a valid token of the user signed in
					token = response.asString("access_token");
					Token issued = token.isBlank() ? null : Manager.of(Security.class).authenticate(token, false);
					if( issued == null || !issued.isFor(user.id()) ) return redirectClientError(relayState, "invalid_token");
				}
				else
					token = Manager.of(Security.class).generateToken(user, op.accessTokenTtl() * 1000L, true, "topic", "http").value();

				// a sign-in through the platform itself was already logged by its provider
				if( !jwt.asString("iss").equals(Common.OP_ISSUER_URL) )
					Manager.of(Logger.class).audit(Security.class, "Authentication succeeded for {} through provider {}", user.name(), op.id());

				// deliver a one-time code to the registered redirect_uri; the app exchanges it for the token at
				// /oidc/token, so the token never transits the url
				return redirectAppCode(relayState, Data.map().put("token", token));
			}
			catch(Exception e)
			{
				Manager.of(Logger.class).info(OidcProvider.class, e);
				return redirectError("server_error", e.getMessage());
			}
		}
	}
	
	private static final Endpoint.Rest.Type response = new Endpoint.Rest() { }
		.target(response_.class)
		.creator(response_::new)
		.template()
		.summary("Handle OpenID response.")
		.description("Handles the response from an external OpenID Provider.")
		.add(new Parameter("state")
			.summary("Internal state")
			.description("The opaque authentication state that was used during initiation of the login request.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("code")
			.summary("Authentication code")
			.description("The authorization code generated by the OpenID provider.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("error")
			.summary("Error code")
			.description("The eventual error code.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("error_description")
			.summary("Error description")
			.description("The eventual error description.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.create()
		.<Endpoint.Rest.Type>cast()
		.url("/oidc/response")
		.method("GET")
		;

	// =============================
	//
	// PKCE token redemption (public clients)
	//
	// =============================

	private static class token_ extends Endpoint.Rest.Type
	{
		public Data process(Data params, User.Type user, Message request)
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));

			String code = params.asString("code");
			if( code == null || code.isBlank() )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Missing code"));

			// single use: the code is read and consumed in one step, before the verifier is checked, so that a stolen
			// code cannot be redeemed twice nor used to brute force the verifier across multiple attempts
			Data data = Common.AppCode.remove(code);
			if( data == null )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Invalid code"));

			if( System.currentTimeMillis() - data.asLong("_time") > Common.OP_AUTH_CODE_TTL * 1000L )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Expired code"));

			if( !data.asString("client").equals(params.asString("client_id")) )
				throw new HttpException(400, Data.map().put("error", "invalid_client").put("error_description", "Client mismatch"));

			boolean ok;
			try { ok = Common.verifyPkce(data.asString("code_challenge_method"), params.asString("code_verifier"), data.asString("code_challenge")); }
			catch(Exception e) { ok = false; }
			if( !ok )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Invalid code_verifier"));

			// a link is made only for the session that asked for it: the same user, presenting the same token
			if( !data.isEmpty("link_user") )
			{
				String bearer = Common.bearerHash(request);
				if( user == null || !user.id().equals(data.asString("link_user")) || bearer == null
					|| !bearer.equals(data.asString("link_token")) )
					throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "The link must be completed by the session that started it"));
				if( !user.active() )
					throw new HttpException(400, Data.map().put("error", "access_denied").put("error_description", "Inactive user"));
				Provider.Type provider = Registry.of(Provider.class).get(data.asString("provider"));
				if( !(provider instanceof OidcProvider.Type) || !provider.active() )
					throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Unknown external provider"));
				User.Type bound;
				try { bound = ((OidcProvider.Type) provider).join(data.get("claims"), user); }
				catch(IllegalStateException e)
				{
					throw new HttpException(400, Data.map().put("error", "already_linked").put("error_description", "This sign-in is already bound to another account"));
				}
				catch(RuntimeException e)
				{
					Manager.of(Logger.class).info(OidcProvider.class, e);
					throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Invalid or expired sign-in"));
				}
				// the claims are checked again when they are bound: expired or foreign claims bind nothing
				if( bound != user )
					throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Invalid or expired sign-in"));
				Manager.of(Logger.class).audit(Security.class, "Provider {} linked by {}", provider.id(), user.name());
				return Data.map().put("linked", true);
			}

			// the lifetime left is the one of the token itself, whichever way it was issued
			Token issued = Manager.of(Security.class).authenticate(data.asString("token"), false);
			if( issued == null || !issued.isValid() )
				throw new HttpException(400, Data.map().put("error", "invalid_grant").put("error_description", "Invalid or expired sign-in"));
			// a token the platform issued to a client remembers the app it is handed to
			if( Common.Issued.client(issued.value()) != null )
				Common.Issued.app(issued.value(), data.asString("client"));

			return Data.map()
				.put("access_token", issued.value())
				.put("token_type", "bearer")
				// a token that never expires is told to live ten years
				.put("expires_in", Math.max(0L, Math.min(10L * 365 * 24 * 3600, (issued.notAfter() - System.currentTimeMillis()) / 1000L)));
		}
	}

	private static final Endpoint.Rest.Type token = new Endpoint.Rest() { }
		.target(token_.class)
		.creator(token_::new)
		.template()
		.summary("Exchange a PKCE authorization code for a token.")
		.description("Redeems a one-time authorization code issued to a registered public client for the associated access token, validating the PKCE code_verifier. No client secret is required. "
			+ "The code of a link sign-in returns {linked: true} instead of a token: it must be redeemed with the bearer token that asked for the link, and binds the external sign-in to that user. "
			+ "When that external sign-in is already bound to another account, the error is already_linked.")
		.add(new Parameter("client_id")
			.summary("The app client id")
			.description("The id of the registered application redeeming the code.")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("code")
			.summary("The authorization code")
			.description("The one-time authorization code received on the redirect_uri.")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("code_verifier")
			.summary("The PKCE code verifier")
			.description("The PKCE code verifier matching the code_challenge sent at login initiation.")
			.optional(false).min(43).max(128)
			.format(Parameter.Format.TEXT))
		.create()
		.<Endpoint.Rest.Type>cast()
		.error(Common::protocolError)
		.url("/oidc/token")
		.method("POST")
		;

	// =============================
	//
	// App registration (admin only, gated by the /api/admin policy)
	//
	// =============================

	private static final Endpoint.Rest.Type appRegister = new Endpoint.Rest() { }
		.template()
		.summary("Register an application.")
		.description("Registers a public client application that may receive tokens from this relying party via PKCE. Returns the client_id and redirect_uri.")
		.add(new Parameter("client_id")
			.summary("The client id")
			.description("The desired client id. A random one is generated when omitted. Reusing an existing id updates that registration.")
			.optional(true).defaultValue("")
			.format(Parameter.Format.TEXT))
		.add(new Parameter("redirect_uri")
			.summary("The redirect uri")
			.description("The exact redirect URI that will receive the authorization code. Either a full http(s) URL, or a single leading-slash path for an instance-local app, in which case the current instance host is prepended at redirect time.")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("name")
			.summary("The application name")
			.description("A human readable name for the application.")
			.optional(true).defaultValue("")
			.format(Parameter.Format.TEXT))
		.add(new Parameter("scopes")
			.summary("The token scopes")
			.description("The scopes of the tokens the application receives, a list of names. When empty, the application receives the platform access token of a platform sign-in, or a token for the http api otherwise.")
			.optional(true)
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_LIST))
		.create()
		.<Endpoint.Rest.Type>cast()
		.process((params, user) ->
		{
			String redirectUri = params.asString("redirect_uri");
			boolean fullUrl = redirectUri != null && (redirectUri.startsWith("https://") || redirectUri.startsWith("http://"));
			boolean localPath = redirectUri != null && redirectUri.startsWith("/") && !(redirectUri.length() > 1 && (redirectUri.charAt(1) == '/' || redirectUri.charAt(1) == '\\'));
			if( !fullUrl && !localPath )
				throw new HttpException(422, "Invalid redirect_uri");

			String clientId = params.asString("client_id");
			if( clientId == null || clientId.isBlank() ) clientId = Manager.of(Security.class).randomHash();

			// no scopes is an empty list, whether the parameter is left out or empty
			Data scopes = Data.list();
			if( params.isList("scopes") )
			{
				for( Data scope : params.get("scopes") )
				{
					if( !scope.isString() || !StringUtils.isAlphaNum(scope.asString()) )
						throw new HttpException(422, "Invalid scope");
					scopes.add(scope.asString());
				}
			}
			else if( !params.isEmpty("scopes") )
				throw new HttpException(422, "Invalid scope");

			Common.App.put(clientId, Data.map()
				.put("client_id", clientId)
				.put("redirect_uri", redirectUri)
				.put("name", params.asString("name"))
				.put("scopes", scopes)
				// the apps the platform registers at boot, as the system, are its own: their sessions manage the keys of their user
				.put("platform", user == User.SYSTEM)
				.put("_time", System.currentTimeMillis()));
			// the apps the platform registers at boot are not logged
			if( user != User.SYSTEM )
				Manager.of(Logger.class).audit(Security.class, "OIDC app {} registered by {}", clientId, user.name());

			return Data.map().put("client_id", clientId).put("redirect_uri", redirectUri);
		})
		.url("/api/admin/oidc/app")
		.method("POST")
		;

	private static final Endpoint.Rest.Type appList = new Endpoint.Rest() { }
		.template()
		.summary("List registered applications.")
		.description("Returns the list of registered public client applications.")
		.create()
		.<Endpoint.Rest.Type>cast()
		.process((params, user) -> Common.App.list())
		.url("/api/admin/oidc/app")
		.method("GET")
		;

	private static final Endpoint.Rest.Type appDelete = new Endpoint.Rest() { }
		.template()
		.summary("Delete a registered application.")
		.description("Removes a registered public client application.")
		.add(new Parameter("client_id")
			.summary("The client id")
			.description("The id of the application to remove.")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.create()
		.<Endpoint.Rest.Type>cast()
		.process((params, user) ->
		{
			Common.App.remove(params.asString("client_id"));
			Manager.of(Logger.class).audit(Security.class, "OIDC app {} deleted by {}", params.asString("client_id"), user.name());
			return null;
		})
		.url("/api/admin/oidc/app")
		.method("DELETE")
		;

	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
}
