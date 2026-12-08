package aeonics.endpoint.meta;

import java.util.Collection;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Message;
import aeonics.entity.Registry;
import aeonics.entity.security.Group;
import aeonics.entity.security.Multifactor;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.oidc.Common;
import aeonics.oidc.TOTP;
import aeonics.oidc.op.OidcProvider;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Tuple;
import aeonics.http.Endpoint.Rest;

@SuppressWarnings("unused")
public class Security 
{
	private Security() { /* no instances */ }
	
	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
	
	private static final Endpoint.Rest.Type me = new Endpoint.Rest() { }
		.template()
		.summary("Retrieves current user's information.")
		.description("This endpoint returns the identity of the authenticated user.")
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			Data roles = Data.list();
			for( Tuple<Entity, Data> r : user.relations("roles") )
			{
				if( r.a != null )
					roles.add(Data.map().put("name", r.a.name()).put("id", r.a.id()));
			}
			
			Data groups = Data.list();
			for( Tuple<Entity, Data> g : user.relations("groups") )
			{
				if( g.a != null )
				{
					groups.add(Data.map().put("name", g.a.name()).put("id", g.a.id()));
					
					for( Tuple<Entity, Data> r : g.a.relations("roles") )
					{
						if( r.a != null && roles.find(d -> d.get("id").equals(r.a.id())) == null )
							roles.add(Data.map().put("name", r.a.name()).put("id", r.a.id()));
					}
				}
			}
			
			return Data.map()
				.put("id", user.id())
				.put("name", user.displayName())
				.put("login", user.name())
				.put("active", user.active())
				.put("attributes", user.valueOf("attributes"))
				.put("anonymous", user == User.ANONYMOUS)
				.put("groups", groups)
				.put("roles", roles)
				.put("mfa", Multifactor.enrolled(user))
				.put("factors", factors(user))
				.put("providers", providers(user));
		})
		.url("/api/security/me")
		.method("GET")
		;
	
	/**
	 * Lists the second factors a user is enrolled with
	 * @param user the user
	 * @return the list of second factors, each with its id, name and type
	 */
	private static Data factors(User.Type user)
	{
		Data list = Data.list();
		for( Multifactor.Type m : Registry.of(Multifactor.class) )
			if( m.enrolled(user) )
				list.add(Data.map().put("id", m.id()).put("name", m.name()).put("type", m.type()));
		return list;
	}
	
	/**
	 * Lists the active providers a user can sign in with
	 * @param user the user
	 * @return the list of providers, each with its id, name and type: <code>local</code>, <code>oidc</code> or <code>other</code>
	 */
	private static Data providers(User.Type user)
	{
		Data list = Data.list();
		if( user == null || user == User.ANONYMOUS ) return list;
		for( Provider.Type p : Registry.of(Provider.class) )
		{
			if( !p.active() || !p.supports(user) ) continue;
			list.add(Data.map().put("id", p.id()).put("name", p.name())
				.put("type", Common.providerType(p)));
		}
		return list;
	}
	
	/**
	 * Returns whether a provider is the local sign-in provider, through which the platform signs its own users in:
	 * every user signing in there is bound to it, so it is never linked nor unlinked by hand
	 * @param provider the provider
	 * @return true if it is the local sign-in provider
	 */
	private static boolean isLocalSignIn(Provider.Type provider)
	{
		return provider.id().equals(Manager.of(Config.class).get(aeonics.manager.Security.class, "local.provider").asString());
	}
	
	private static final Endpoint.Rest.Type selfLink = new Endpoint.Rest() { }
		.template()
		.summary("Link an external provider")
		.description("This endpoint starts linking an external sign-in provider to the current user. It returns a one-time ticket "
			+ "to pass as the link parameter of a PKCE provider sign-in (/oidc/login). The binding is made only when the code of that "
			+ "sign-in is redeemed at /oidc/token with its PKCE verifier and the same bearer token that asked for the ticket. "
			+ "The ticket expires with the sign-in requests. A token issued to a client application other than the apps of the platform (its panel and console) is refused.")
		.add(new Parameter("provider")
			.summary("Provider")
			.description("The id of the external provider to link")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.ID)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			refuseClientToken(request);
			// the link is tied to the token that asks for it: only that session can complete it
			String token = Common.bearerHash(request);
			if( user == null || user == User.ANONYMOUS || token == null ) throw new HttpException(401);
			
			Provider.Type provider = Registry.of(Provider.class).get(data.asString("provider"));
			if( !(provider instanceof OidcProvider.Type) || !provider.active() ) throw new HttpException(400, "Unknown external provider");
			if( isLocalSignIn(provider) ) throw new HttpException(400, "The local sign-in provider is not linked");
			if( provider.supports(user) ) throw new HttpException(400, "This provider is already linked");
			if( Common.Code.count() > Manager.of(Config.class).get(aeonics.manager.Security.class, "oidc.op.auth_code.max").asInt() )
				throw new HttpException(429, "Too many pending requests");
			
			// the ticket ties the sign-in that follows to this user: one use, and it expires with the sign-in requests
			String ticket = Common.LINK_TICKET_PREFIX + Manager.of(aeonics.manager.Security.class).randomHash();
			Common.Code.put(ticket, Data.map()
				.put("link_user", user.id())
				.put("link_token", token)
				.put("provider", provider.id())
				.put("_time", System.currentTimeMillis()));
			
			return Data.map().put("ticket", ticket);
		})
		.url("/api/security/me/link")
		.method("POST")
		;
	
	private static final Endpoint.Rest.Type selfUnlink = new Endpoint.Rest() { }
		.template()
		.summary("Unlink an external provider")
		.description("This endpoint removes every binding of an external sign-in provider from the current user. "
			+ "It is refused when that provider is the only active way for the user to sign in, and for the local sign-in provider.")
		.add(new Parameter("provider")
			.summary("Provider")
			.description("The id of the external provider to unlink")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.ID)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((data, user) ->
		{
			if( user == null || user == User.ANONYMOUS ) throw new HttpException(401);
			
			Provider.Type provider = Registry.of(Provider.class).get(data.asString("provider"));
			if( !(provider instanceof OidcProvider.Type) ) throw new HttpException(400, "This provider is not linked");
			if( isLocalSignIn(provider) ) throw new HttpException(400, "The local sign-in provider is not unlinked");
			
			// the checks and the unlink are one step per user: two unlinks of a user never both see another provider left
			synchronized( user.lock() )
			{
				if( !provider.supports(user) ) throw new HttpException(400, "This provider is not linked");
				
				boolean other = false;
				for( Provider.Type p : Registry.of(Provider.class) )
					if( p != provider && p.active() && p.supports(user) ) other = true;
				if( !other ) throw new HttpException(400, "This provider is the only way to sign in");
				
				provider.leave(user);
			}
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Provider {} unlinked by {}", provider.id(), user.name());
			return Data.map().put("success", true);
		})
		.url("/api/security/me/link")
		.method("DELETE")
		;
	
	private static final Endpoint.Rest.Type logout = new Endpoint.Rest() { }
		.template()
		.summary("Logout and invalidate the current token.")
		.description("This endpoint logs out the user by invalidating the current associated tokens.")
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( user != User.ANONYMOUS && !request.metadata().isEmpty("token") )
				Manager.of(aeonics.manager.Security.class).revokeToken(request.metadata().get("token").get());
			return Data.map().put("success", true);
		})
		.url("/api/security/logout")
		.method("POST")
		;

	private static final Endpoint.Rest.Type check = new Endpoint.Rest() { }
		.template()
		.summary("Check security permissions")
		.description("This endpoint checks if the currently authenticated user has explicit permissions (allowed or denied) for a given scope, considering additional constraints (context) if provided.")
		.add(new Parameter("scope")
			.summary("Scope of the security context")
			.description("Usually the scope matches a user role. However, there might be other application-specific scopes applicable.")
			.optional(true)
			.format(Parameter.Format.TEXT)
			.defaultValue("topic"))
		.add(new Parameter("context")
			.summary("Specific security context")
			.description("The security context is a key-value pair of settings and parameters that are specific for each scope.")
			.optional(true)
			.rule(Parameter.Rule.JSON_MAP)
			.format(Parameter.Format.JSON)
			.defaultValue(() -> Data.map()))
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !params.isMap("context") )
				throw new HttpException(422, "Invalid context");
			
			boolean denied = Manager.of(aeonics.manager.Security.class).isExplicitlyDenied(user, params.asString("scope"), params.get("context"));
			boolean allowed = Manager.of(aeonics.manager.Security.class).isExplicitlyAllowed(user, params.asString("scope"), params.get("context"));
			boolean granted = allowed && !denied;
			
			return Data.map()
				.put("denied", denied)
				.put("allowed", allowed)
				.put("granted", granted)
				.put("id", user.id())
				.put("name", user.displayName())
				.put("login", user.name())
				.put("anonymous", user == User.ANONYMOUS);
		})
		.url("/api/security/check")
		.method("POST")
		;
		
	private static final Endpoint.Rest.Type selfPassword = new Endpoint.Rest() { }
		.template()
		.summary("Change password")
		.description("This endpoint can be used to change the current user password. All user tokens are invalidated.")
		.add(new Parameter("current_password")
			.summary("Current password")
			.description("The current user password for verification")
			.format(Parameter.Format.TEXT)
			.optional(false))
		.add(new Parameter("password")
			.summary("Password")
			.description("The new user password")
			.format(Parameter.Format.TEXT)
			.optional(false))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code, required when the user is enrolled with a second factor.")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.optional(true)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user) ->
		{
			Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
			if( provider == null ) throw new HttpException(500, "Security provider unavailable");

			// verify current password, throttled like a login so a stolen token cannot brute force it
			User.Type check = Manager.of(aeonics.manager.Security.class).authenticate(provider, Data.map().put("username", user.name()).put("password", data.asString("current_password")));
			if( !check.id().equals(user.id()) ) throw new HttpException(400, "Invalid current password");
			// a session token does not prove its holder has the second factor: the change asks for its proof too
			if( Multifactor.enrolled(user) )
			{
				if( !Manager.of(aeonics.manager.Security.class).confirm(user, data.get("mfa")) )
					throw new HttpException(400, "Invalid multifactor confirmation");
			}
			else Manager.of(aeonics.manager.Security.class).recordSuccessfulAuthentication(user.id());

			// leave and rejoin
			provider.leave(user);
			provider.join(Data.map().put("password", data.asString("password")).put("username", user.name()), user);
			
			// invalidate all tokens
			Manager.of(aeonics.manager.Security.class).clearTokens(user);
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Password changed by {}", user.name());
			
			return Data.map().put("success", true);
		})
		.url("/api/security/me")
		.method("PATCH")
		;
	
	private static final Endpoint.Rest.Type selfName = new Endpoint.Rest() { }
		.template()
		.summary("Update user")
		.description("This endpoint can be used to change the current user display name. Display names may repeat.")
		.add(new Parameter("name")
			.summary("Display name")
			.description("The new user display name")
			.format(Parameter.Format.TEXT)
			.max(200).min(1)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((data, user) ->
		{
			Factory.of(User.class).get(User.class).update(Data.map().put("parameters", Data.map().put("display_name", data.asString("name"))), user);
			
			return Data.map().put("success", true);
		})
		.url("/api/security/me")
		.method("POST")
		;
		
	private static final Endpoint.Rest.Type selfReset = new Endpoint.Rest() { }
		.template()
		.summary("Remove a second factor")
		.description("Removes the named second factor of the current user; the proof of any of the user's second factors confirms the request.")
		.add(new Parameter("factor")
			.summary("Second factor")
			.description("The id of the second factor to remove, as listed in the factors of the current user.")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.ID)
			.optional(false))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The proof of any second factor of the user, a map such as {\"code\": \"123456\"} for its current code, required as proof of ownership when the user is enrolled with the named one.")
			.optional(true)
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user) ->
		{
			Multifactor.Type factor = Registry.of(Multifactor.class).get(data.asString("factor"));
			if( factor == null ) throw new HttpException(400, "Unknown second factor");
			// nothing to opt out of when the user is not enrolled with it; the proof of any factor of the user proves the ownership
			if( !factor.enrolled(user) ) return Data.map().put("success", true);
			if( !Manager.of(aeonics.manager.Security.class).confirm(user, data.get("mfa")) )
				throw new HttpException(400, "Second factor proof mismatch");

			factor.forget(user);
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Second factor {} removed by {}", factor.id(), user.name());

			return Data.map().put("success", true);
		})
		.url("/api/security/me/mfa")
		.method("DELETE")
		;
		
	private static final Endpoint.Rest.Type selfTokenList = new Endpoint.Rest() { }
		.template()
		.summary("Fetch all api keys")
		.description("This endpoint returns all bearer tokens currently active for the current user.")
		.add(new Parameter("scopes")
			.summary("Scopes")
			.description("Optional list of token scopes to match (JSON list)")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_LIST)
			.optional(true))
		.create()
		.<Rest.Type>cast()
		.process((data, user) ->
		{
			Data scopes = data.get("scopes");
			
			Data result = Data.list();
			Manager.of(aeonics.manager.Security.class)
				.listTokens(user)
				.stream()
				.filter(t ->
				{
					if( !t.isValid() ) return false;
					if( scopes.isEmpty() ) return true;
					for( Data s : scopes )
						if( !t.inScope(s.asString()) )
							return false;
					return true;
				})
				.forEach(t -> result.add(t.exportWithValue()));
				
			return result;
		})
		.url("/api/security/me/token")
		.method("GET")
		;
		
	/**
	 * Refuses a request made with a token the OIDC provider issued to a client application: a client acts within what
	 * the user granted it, and minting the keys of the user or linking an identity to its account is never part of it.
	 * The apps the platform registers itself (its panel and console) act for their user and are not refused.
	 * @param request the request
	 */
	private static void refuseClientToken(Message request)
	{
		Object token = request.metadata().get("token").get();
		if( !(token instanceof Token) ) return;
		String value = ((Token) token).value();
		if( Common.Issued.client(value) == null ) return;
		// the apps of the platform itself (its panel and console) act for their user, the apps of others do not
		String app = Common.Issued.app(value);
		if( app != null && Common.App.platform(app) ) return;
		throw new HttpException(400, "Not allowed with a token issued to a client application");
	}
	
	private static final Endpoint.Rest.Type selfTokenGenerate = new Endpoint.Rest() { }
		.template()
		.summary("Generate api key")
		.description("This endpoint generates and returns a bearer token (api key) for the current user with the specified scopes. A user enrolled with a second factor gives its proof, and a token issued to a client application other than the apps of the platform (its panel and console) is refused.")
		.add(new Parameter("scopes")
			.summary("Scopes")
			.description("List of token scopes to include in the token")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_LIST)
			.optional(false))
		.add(new Parameter("validity")
			.summary("Validity")
			.description("Time based validity for this token in milliseconds. A value <= 0 means unlimited. Default value is 0")
			.format(Parameter.Format.NUMBER)
			.rule(Parameter.Rule.INTEGER)
			.optional(true)
			.defaultValue(0))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code, required when the user is enrolled with a second factor.")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.optional(true)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			refuseClientToken(request);
			Data scopes = data.get("scopes");
			if( scopes.isEmpty() ) throw new HttpException(400, "Missing scopes");
			// a token does not prove its holder has the second factor: a new key asks for its proof
			if( Multifactor.enrolled(user) && !Manager.of(aeonics.manager.Security.class).confirm(user, data.get("mfa")) )
				throw new HttpException(400, "Invalid multifactor confirmation");
			
			String[] list = new String[scopes.size()];
			for( int i = 0; i < list.length; i++ )
				list[i] = scopes.asString(i);
			
			Token token = Manager.of(aeonics.manager.Security.class).generateToken(user, data.asLong("validity"), false, list);
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Token with scopes {} created by {}", token.scopes(), user.name());
			
			return Data.map().put("token", token.exportWithValue());
		})
		.url("/api/security/me/token")
		.method("POST")
		;
		
	private static final Endpoint.Rest.Type selfTokenRemove = new Endpoint.Rest() { }
		.template()
		.summary("Remove api key")
		.description("This endpoint removes the specified token for the current user.")
		.add(new Parameter("token")
			.summary("Token")
			.description("The token to remove")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.HEXA)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((data, user) ->
		{
			Collection<Token> tokens = Manager.of(aeonics.manager.Security.class).listTokens(user);
			Token token = tokens.stream()
				.filter(t -> t.value().equals(data.asString("token")))
				.findFirst()
				.orElse(null);
			
			if( token != null )
			{
				Manager.of(aeonics.manager.Security.class).revokeToken(token);
				Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Token with scopes {} revoked by {}", token.scopes(), user.name());
			}
			
			return Data.map().put("success", true);
		})
		.url("/api/security/me/token")
		.method("DELETE")
		;
		
	private static final Endpoint.Rest.Type selfTokenRotate = new Endpoint.Rest() { }
		.template()
		.summary("Rotate api key")
		.description("This endpoint rotates the specified token for the current user, the new value is returned. A user enrolled with a second factor gives its proof, and a token issued to a client application other than the apps of the platform (its panel and console) is refused.")
		.add(new Parameter("token")
			.summary("Token")
			.description("The token to rotate")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.HEXA)
			.optional(false))
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code, required when the user is enrolled with a second factor.")
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP)
			.optional(true)
			.max(4096))
		.create()
		.<Rest.Type>cast()
		.process((data, user, request) ->
		{
			refuseClientToken(request);
			Collection<Token> tokens = Manager.of(aeonics.manager.Security.class).listTokens(user);
			Token token = tokens.stream()
				.filter(t -> t.value().equals(data.asString("token")))
				.findFirst()
				.orElse(null);
			
			if( token == null )
				throw new HttpException(400, "Invalid token");
			
			// a token does not prove its holder has the second factor: a new key value asks for its proof
			if( Multifactor.enrolled(user) && !Manager.of(aeonics.manager.Security.class).confirm(user, data.get("mfa")) )
				throw new HttpException(400, "Invalid multifactor confirmation");
			
			Token rotate = Manager.of(aeonics.manager.Security.class).generateToken(user, token.validity(), false, token.scopes().toArray(new String[0]));
			Manager.of(aeonics.manager.Security.class).revokeToken(token);
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Token with scopes {} rotated by {}", rotate.scopes(), user.name());
			
			return Data.map().put("token", rotate.exportWithValue());
		})
		.url("/api/security/me/token")
		.method("PATCH")
		;
}
