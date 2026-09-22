package aeonics.oidc.op;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Registry;
import aeonics.entity.security.Group;
import aeonics.entity.security.Provider;
import aeonics.entity.security.User;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.manager.Vault;
import aeonics.oidc.Common;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.template.Relationship;
import aeonics.template.Template;
import aeonics.util.Http;
import aeonics.util.Tuples.Tuple;

public class OidcProvider extends Provider
{
	public static class Type extends Provider.Remote
	{
		private Data urls = null;
		private Data jwks = null;
		
		private void fetchWellKnownIfNeeded()
		{
			if( urls != null && urls.isMap() ) return;
			synchronized(this)
			{
				String url = valueOf("wellknown").asString();
				urls = Http.get(url, null, null, "GET", 0, url.startsWith(Common.OP_ISSUER_URL) ? Http.trustAll() : null);
			}
			
			if( !urls.isMap() ) throw new RuntimeException("Invalid /.well-known/openid-configuration file");
			boolean check = false;
			for( Data rts : urls.get("response_types_supported") )
			{
				if( rts.asString().equals("code") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible response_types_supported");
			
			check = false;
			for( Data rts : urls.get("id_token_signing_alg_values_supported") )
			{
				if( rts.asString().equals("RS256") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible id_token_signing_alg_values_supported");
			
			check = false;
			for( Data rts : urls.get("token_endpoint_auth_methods_supported") )
			{
				if( rts.asString().equals("client_secret_post") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible token_endpoint_auth_methods_supported");
			
			check = false;
			for( Data rts : urls.get("grant_types_supported") )
			{
				if( rts.asString().equals("authorization_code") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible grant_types_supported");
			
			check = false;
			for( Data rts : urls.get("scopes_supported") )
			{
				if( rts.asString().equals("openid") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible scopes_supported");
		}
		
		private void fetchJwks(boolean force)
		{
			if( jwks != null && jwks.isMap() && !force ) return;
			fetchWellKnownIfNeeded();
			synchronized(this)
			{
				String url = urls.asString("jwks_uri");
				jwks = Http.get(url, null, null, "GET", 0, url.startsWith(Common.OP_ISSUER_URL) ? Http.trustAll() : null);
				jwks = jwks.get("keys");
			}
			if( !jwks.isList() ) throw new RuntimeException("Invalid jwks file");
		}

		/**
		 * Invalidates the cached OIDC discovery document and JWKS so they are refetched
		 * from the {@code wellknown} url on next use.
		 */
		public void refresh()
		{
			synchronized(this)
			{
				urls = null;
				jwks = null;
			}
		}

		public String issuer() { fetchWellKnownIfNeeded(); return urls.asString("issuer"); }
		public String autorizeUrl() { fetchWellKnownIfNeeded(); return urls.asString("authorization_endpoint"); }
		public String tokenUrl() { fetchWellKnownIfNeeded(); return urls.asString("token_endpoint"); }
		public String userInfoUrl() { fetchWellKnownIfNeeded(); return urls.asString("userinfo_endpoint"); }
		public PublicKey publicKey(String id)
		{
			fetchJwks(false);
			Data key = null;
			for( Data k : jwks )
			{
				if( k.asString("kid").equals(id) )
				{
					key = k;
					break;
				}
			}
			
			if( key == null )
			{
				fetchJwks(true);
				for( Data k : jwks )
				{
					if( k.asString("kid").equals(id) )
					{
						key = k;
						break;
					}
				}
			}
			
			if( key == null ) throw new RuntimeException("Unknown signing key " + id);
			
			try
			{
	            return KeyFactory.getInstance("RSA").generatePublic(
	            	new RSAPublicKeySpec(
	            		new BigInteger(1, Base64.getDecoder().decode(key.asString("n").getBytes())), 
	            		new BigInteger(1, Base64.getDecoder().decode(key.asString("e").getBytes()))));
			}
			catch(Exception e)
			{
				throw new RuntimeException("Broken signing key " + id);
			}
		}
		
		public String clientId() { return valueOf("client_id").asString(); }
		public String clientSecret() { return valueOf("client_secret").asString(); }
		public String loginPageRedirectUrl() { return Common.OP_ISSUER_URL + "/oidc/login?provider=" + id(); }
		public String redirectUri() { return Common.OP_ISSUER_URL + "/oidc/response"; }

		/**
		 * The name of the claim carrying the external group identifiers, defaulting to {@code groups}.
		 * @return the group claim name
		 */
		public String groupClaim() { String c = valueOf("group_claim").asString(); return c.isBlank() ? "groups" : c; }

		/**
		 * The validity in seconds of the access tokens issued to users of this provider, falling back to
		 * {@link Common#OP_ACCESS_TOKEN_TTL} when not configured.
		 * @return the access token time-to-live in seconds
		 */
		public long accessTokenTtl() { long ttl = valueOf("access_token_ttl").asLong(); return ttl > 0 ? ttl : Common.OP_ACCESS_TOKEN_TTL; }

		/**
		 * Fetches the userinfo claims from the provider using the given access token. This is used to obtain
		 * claims (typically groups) that the provider does not embed in the id_token.
		 * @param accessToken the access token returned alongside the id_token
		 * @return the userinfo claims as a map, or null if they could not be fetched
		 */
		public Data userInfo(String accessToken)
		{
			if( accessToken == null || accessToken.isBlank() ) return null;
			String url = userInfoUrl();
			return Http.get(url, null, Data.map().put("Authorization", "Bearer " + accessToken), "GET", 0,
				url.startsWith(Common.OP_ISSUER_URL) ? Http.trustAll() : null);
		}

		public boolean supports(String user)
		{
			if( user == null ) return false;
			User.Type u = Registry.of(User.class).get((x) -> user.equals(x.login()));
			if( u == null ) return false;
			Data match = privateData(u);
			return match != null && match.isList("sub") && match.size() > 0;
		}

		public User.Type authenticate(Data context)
		{
			if( context == null || !context.isMap() || !context.containsKey("sub") || !context.asString("iss").equals(issuer()) ) return null;
			if( !context.asString("aud").equals(clientId()) || (context.asLong("exp")*1000) < System.currentTimeMillis() ) return null;
			
			String sub = context.asString("sub");
			Data data = Manager.of(Vault.class).get(Manager.of(Security.class).hash(id() + "." + sub), this);
			if( data == null || data.isEmpty() ) return null;
			
			// caution, we auth based on the user ID, not the login. See #join()
			return Registry.of(User.class).get((u) -> data.asString("user").equals(u.id()));
		}
		
		public User.Type populate(String user_id)
		{
			return null;
		}
		
		public synchronized User.Type join(Data context, User.Type existing)
		{
			if( context == null || !context.isMap() || !context.containsKey("sub") || !context.asString("iss").equals(issuer()) ) return null;
			if( !context.asString("aud").equals(clientId()) || (context.asLong("exp")*1000) < System.currentTimeMillis() ) return null;
			
			String sub = context.asString("sub");
			String login = context.asString("email");
			String name = context.asString("name");
			
			// check for clash
			if( existing == null )
			{
				// canonical match: the sub is already bound to a user id in the vault. This survives a
				// login/email change at the provider, so it must be checked before the fuzzier fallbacks
				// below, otherwise a changed email would spawn a duplicate user.
				Data reverse = Manager.of(Vault.class).get(Manager.of(Security.class).hash(id() + "." + sub), this);
				User.Type user = (reverse != null && !reverse.isEmpty())
					? Registry.of(User.class).get((u) -> reverse.asString("user").equals(u.id()))
					: null;
				// then check by id using sub
				if( user == null ) user = Registry.of(User.class).get((u) -> sub.equals(u.id()));
				// then check on login using email
				if( user == null ) user = Registry.of(User.class).get((u) -> login.equals(u.login()));
				// then check on login using sub
				if( user == null ) user = Registry.of(User.class).get((u) -> sub.equals(u.login()));

				if( user != null ) existing = user;
			}
			
			if( existing != null )
			{
				// associate to existing user
				Data bind = privateData(existing);
				if( bind == null || !bind.isList("sub") ) bind = Data.map().put("sub", Data.list());
				for( Data b : bind.get("sub") )
					if( b.asString().equals(sub) )
						return existing;
				
				bind.get("sub").add(sub);
				privateData(existing, bind);
				
				// reverse bind
				Manager.of(Vault.class).set(Manager.of(Security.class).hash(id() + "." + sub), Data.map().put("user", existing.id()), this);
				return existing;
			}
			else
			{
				// create user
				existing = Factory.of(User.class).get(User.class).create(Data.map().put("parameters", Data.map()
					.put("login", login.isBlank() ? sub : login)
					.put("active", true)))
					.name(name.isBlank() ? login.isBlank() ? sub : login : name);
				// bind him
				privateData(existing, Data.map().put("sub", Data.list().add(sub)));
				// reverse bind
				Manager.of(Vault.class).set(Manager.of(Security.class).hash(id() + "." + sub), Data.map().put("user", existing.id()), this);
				
				return existing;
			}
		}
		
		/**
		 * Reconciles the user's group memberships against this provider's configuration and the claims of the
		 * current login. The user is placed into every {@code default_groups} entry and into every mapped group
		 * whose external value appears in the {@link #groupClaim()} claim. Provider-managed groups (the default
		 * groups plus every group named in the mapping) that are no longer granted by the claims are removed.
		 * Groups assigned by any other means are left untouched, so local grants are never lost.
		 *
		 * <p>Roles follow from group membership (see {@link Group}), so this is also how role assignment and
		 * revocation propagate from the identity provider on each login.</p>
		 * @param user the user to reconcile, typically the result of {@link #join(Data, User.Type)}
		 * @param claims the verified claims of the current login (id_token or userinfo)
		 */
		public synchronized void provision(User.Type user, Data claims)
		{
			if( user == null ) return;

			// the external group values carried by this login
			Set<String> present = new HashSet<>();
			Data claim = claims == null ? null : claims.get(groupClaim());
			if( claim != null && claim.isList() )
				for( Data v : claim ) present.add(v.asString());
			else if( claim != null && !claim.isNull() )
				present.add(claim.asString());

			// desired = default groups + mapped groups whose value is present
			// managed = default groups + every mapped group (the only groups we are allowed to remove)
			Set<String> desired = new HashSet<>();
			Set<String> managed = new HashSet<>();
			for( Tuple<Entity, Data> g : relations("default_groups") )
				if( g.a != null ) { desired.add(g.a.id()); managed.add(g.a.id()); }
			for( Tuple<Entity, Data> m : relations("group_mapping") )
			{
				if( m.a == null ) continue;
				managed.add(m.a.id());
				if( present.contains(m.b.asString("claim")) ) desired.add(m.a.id());
			}

			// grant missing desired groups
			for( String gid : desired )
			{
				Group.Type g = Registry.of(Group.class).get(gid);
				if( g != null && !user.isMemberOf(g) ) user.addRelation("groups", g);
			}

			// revoke provider-managed groups that are no longer desired, never touching local grants
			for( String gid : managed )
			{
				if( desired.contains(gid) ) continue;
				Group.Type g = Registry.of(Group.class).get(gid);
				if( g != null && user.isMemberOf(g) ) user.removeRelation("groups", g);
			}
		}

		public synchronized void leave(User.Type user)
		{
			if( user == null ) return;
			Data p = privateData(user);
			if( p == null || p.isEmpty() ) return;
			
			privateData(user, null);
			for( Data sub : p )
				Manager.of(Vault.class).remove(Manager.of(Security.class).hash(id() + "." + sub), this);
		}
		
		@Override
		public Data export()
		{
			return super.export()
				.put("redirect_uri", redirectUri());
		}
	}
	
	protected Class<? extends Type> defaultTarget() { return OidcProvider.Type.class; }
	protected Supplier<? extends Type> defaultCreator() { return OidcProvider.Type::new; }

	@Override
	public Template<? extends Provider.Type> template()
	{
		return super.template()
			.summary("OIDC Identity Provider")
			.description("Delegates the authentication to an OIDC Identity Provider. Users must be provisionned in the system to match successfully.")
			.add(new Parameter("wellknown")
				.summary("Well known OpenID Configuration URL")
				.description("The full URL to the /.well-known/openid-configuration file.")
				.format(Parameter.Format.TEXT))
			.add(new Parameter("client_id")
				.summary("Client ID")
				.description("The client ID provided by the OIDC Provider.")
				.format(Parameter.Format.TEXT))
			.add(new Parameter("client_secret")
				.summary("Client secret")
				.description("The client secret provided by the OIDC Provider.")
				.format(Parameter.Format.PASSWORD))
			.add(new Parameter("group_claim")
				.summary("Group claim")
				.description("The name of the claim (in the id_token or userinfo) that carries the list of external group identifiers. Defaults to 'groups'.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("groups"))
			.add(new Parameter("access_token_ttl")
				.summary("Access token TTL")
				.description("Validity in seconds of the access tokens issued to users authenticated through this provider.")
				.format(Parameter.Format.NUMBER)
				.rule(Parameter.Rule.INTEGER)
				.optional(true)
				.defaultValue(Common.OP_ACCESS_TOKEN_TTL))
			.add(new Relationship("default_groups")
				.category(Group.class)
				.summary("Default groups")
				.description("Groups that every user authenticated through this provider is placed into, regardless of claims. Roles are inherited from these groups."))
			.add(new Relationship("group_mapping")
				.category(Group.class)
				.summary("Group mapping")
				.description("Maps an external group identifier, as it appears in the group claim, to an internal group. Membership is reconciled on every login: the user gains the group when the value is present and loses it when absent.")
				.add(new Parameter("claim")
					.summary("External group value")
					.description("The exact value, as it appears in the provider's group claim, that grants membership to the related group.")
					.format(Parameter.Format.TEXT)))
			;
	}
}
