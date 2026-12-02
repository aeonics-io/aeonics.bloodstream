package aeonics.oidc.op;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import aeonics.data.Data;
import aeonics.entity.Entity;
import aeonics.entity.Registry;
import aeonics.entity.security.Group;
import aeonics.entity.security.Provider;
import aeonics.entity.security.User;
import aeonics.manager.Logger;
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
		/**
		 * The key, in the provider's private data for a user, of the list of subject values bound to that user.
		 * This is a storage key and not a claim name: it is unrelated to {@link Type#subjectClaim()} and stays
		 * the same whichever claim the subject was read from, because it is already persisted for every user
		 * that has ever joined.
		 */
		private static final String BOUND_SUBJECTS = "sub";

		private Data urls = null;
		private Data jwks = null;
		
		private void fetchWellKnownIfNeeded()
		{
			if( urls != null && urls.isMap() ) return;
			String url = valueOf("wellknown").asString();
			Data fetched;
			synchronized(this)
			{
				fetched = Http.get(url, null, null, "GET", 0, url.startsWith(Common.OP_ISSUER_URL) ? Http.trustAll() : null);
			}
			
			if( fetched == null || !fetched.isMap() ) throw new RuntimeException("Invalid /.well-known/openid-configuration file");
			
			// the issuer is the discovery url without its well-known suffix, exactly (OpenID Connect Discovery section 4.3)
			String suffix = "/.well-known/openid-configuration";
			String expected = url.endsWith(suffix) ? url.substring(0, url.length() - suffix.length()) : null;
			if( expected == null || !expected.equals(fetched.asString("issuer")) )
				throw new RuntimeException("The issuer " + fetched.asString("issuer") + " does not match the discovery url " + url);
			boolean check = false;
			for( Data rts : fetched.get("response_types_supported") )
			{
				if( rts.asString().equals("code") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible response_types_supported");
			
			check = false;
			for( Data rts : fetched.get("id_token_signing_alg_values_supported") )
			{
				if( rts.asString().equals("RS256") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible id_token_signing_alg_values_supported");
			
			check = false;
			for( Data rts : fetched.get("token_endpoint_auth_methods_supported") )
			{
				if( rts.asString().equals("client_secret_post") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible token_endpoint_auth_methods_supported");
			
			check = false;
			for( Data rts : fetched.get("grant_types_supported") )
			{
				if( rts.asString().equals("authorization_code") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible grant_types_supported");
			
			check = false;
			for( Data rts : fetched.get("scopes_supported") )
			{
				if( rts.asString().equals("openid") )
				{
					check = true;
					break;
				}
			}
			if( !check ) throw new RuntimeException("Incompatible scopes_supported");
			
			// only a document that passed every check is kept
			urls = fetched;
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
	            		new BigInteger(1, decodeJwk(key.asString("n"))), 
	            		new BigInteger(1, decodeJwk(key.asString("e")))));
			}
			catch(Exception e)
			{
				throw new RuntimeException("Broken signing key " + id);
			}
		}
		
		/**
		 * Decodes a JWK base64url value (RFC 7518 sec. 6.3.1), also accepting the standard Base64 alphabet.
		 */
		private static byte[] decodeJwk(String value)
		{
			return Base64.getUrlDecoder().decode(value.replace('+', '-').replace('/', '_'));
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
		 * The name of the claim carrying the subject: the value that identifies the user at the provider and is
		 * bound to a local user id, defaulting to {@code sub}.
		 *
		 * <p><b>Caution:</b> changing this on a provider that already has joined users invalidates their
		 * bindings: their next sign-in is no longer linked to their account (see {@link #join(Data, User.Type)}). It is
		 * refused while their login is the name of that account, otherwise it creates a new account.</p>
		 * @return the subject claim name
		 */
		public String subjectClaim() { String c = valueOf("subject_claim").asString(); return c.isBlank() ? "sub" : c; }

		/**
		 * The name of the claim used as the login of a user created by this provider, defaulting to {@code email}.
		 * @return the login claim name
		 */
		public String loginClaim() { String c = valueOf("login_claim").asString(); return c.isBlank() ? "email" : c; }

		/**
		 * The name of the claim used as the friendly name of a user created by this provider, defaulting to
		 * {@code name}.
		 * @return the name claim name
		 */
		public String nameClaim() { String c = valueOf("name_claim").asString(); return c.isBlank() ? "name" : c; }

		/**
		 * The mapping of local user attributes to the claims that feed them, keyed by attribute name.
		 * @return the attribute mapping, possibly empty
		 */
		public Data attributeMapping() { Data m = valueOf("attribute_mapping"); return m != null && m.isMap() ? m : Data.map(); }

		/**
		 * The space-separated scopes requested at the authorization endpoint, defaulting to
		 * {@code openid email profile}.
		 *
		 * <p>A provider only releases the claims covered by the granted scopes, in the id_token as well as from
		 * the userinfo endpoint, so a mapping that reads a claim outside the standard profile normally needs its
		 * scope added here. The list must contain {@code openid}, otherwise no id_token is issued at all.</p>
		 * @return the space-separated scope list
		 */
		public String scopes() { String s = valueOf("scopes").asString(); return s.isBlank() ? "openid email profile" : s; }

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

		/**
		 * Returns the claims describing this login, to be passed to {@link #join(Data, User.Type)} and
		 * {@link #provision(User.Type, Data)}. Providers are free to serve part of the profile from the userinfo
		 * endpoint only, so when any claim this provider is configured to read is absent from the id_token, the
		 * userinfo claims are fetched once and merged <i>underneath</i> it: every key the verified id_token
		 * carries wins, which keeps {@code iss}, {@code aud} and {@code exp} out of reach of the userinfo
		 * response. Failing to reach the endpoint degrades to the id_token alone rather than failing the login.
		 *
		 * <p>Logins issued by our own OP are never completed from userinfo: the id_token is authoritative.</p>
		 * @param jwt the verified id_token claims
		 * @param accessToken the access token returned alongside the id_token
		 * @return the merged claims, or the id_token claims unchanged
		 */
		public Data claims(Data jwt, String accessToken)
		{
			if( jwt == null || !jwt.isMap() ) return jwt;
			if( jwt.asString("iss").equals(Common.OP_ISSUER_URL) ) return jwt;

			Set<String> wanted = new HashSet<>();
			wanted.add(subjectClaim());
			wanted.add(loginClaim());
			if( relations("group_mapping").iterator().hasNext() ) wanted.add(groupClaim());
			for( Map.Entry<String, Data> a : attributeMapping().entrySet() )
				wanted.add(a.getValue().asString());

			boolean complete = true;
			for( String c : wanted )
				if( !c.isBlank() && jwt.get(c).isNull() ) { complete = false; break; }
			if( complete ) return jwt;

			Data userinfo = null;
			try { userinfo = userInfo(accessToken); }
			catch(Exception e) { Manager.of(Logger.class).info(OidcProvider.class, e); }
			if( userinfo == null || !userinfo.isMap() ) return jwt;

			// a userinfo response that is not about the subject of this id_token is not ours to trust
			String sub = jwt.asString("sub");
			if( !sub.isBlank() && !sub.equals(userinfo.asString("sub")) ) return jwt;

			Data merged = Data.map();
			for( Map.Entry<String, Data> c : userinfo.entrySet() ) merged.put(c.getKey(), c.getValue());
			for( Map.Entry<String, Data> c : jwt.entrySet() ) merged.put(c.getKey(), c.getValue());
			return merged;
		}

		public boolean supports(String user)
		{
			if( user == null ) return false;
			return supports(Registry.of(User.class).<User.Type>get(user.strip()));
		}

		public boolean supports(User.Type user)
		{
			if( user == null ) return false;
			Data match = privateData(user);
			return match != null && match.isList(BOUND_SUBJECTS) && match.get(BOUND_SUBJECTS).size() > 0;
		}

		/**
		 * Never authenticates: always returns null.
		 * <p>The proof of a federated identity is the id_token signed by the provider. It is verified in the
		 * login redirect flow, which then binds the user with {@link #join(Data, User.Type)}. Credentials given
		 * directly (a login form, a password grant) carry no such proof: a list of claims can be written by anyone.</p>
		 * @param context ignored
		 * @return null
		 */
		public User.Type authenticate(Data context)
		{
			return null;
		}
		
		public User.Type populate(String user_id)
		{
			return null;
		}
		
		/**
		 * Binds the verified claims of a sign-in to a user. Only a subject this provider already bound links an existing
		 * user: the claims are written by the identity provider, so it never chooses an account by a local id, a login
		 * or an email. The one exception is the platform's own identity provider, whose subject is the id of the local
		 * user it signed in. Without such a binding, the given existing user is bound (an explicit link by its owner), or a
		 * new user is created, named after the login claim, or the subject when there is none.
		 * @param context the verified claims
		 * @param existing the user that links this provider, or null for a sign-in
		 * @return the bound user, or null if the claims are not for this provider, expired or without a subject
		 * @throws IllegalStateException if the login of a new user is already the name of another account, or the
		 * subject is already bound to another account than the given one
		 */
		public synchronized User.Type join(Data context, User.Type existing)
		{
			if( context == null || !context.isMap() || !context.asString("iss").equals(issuer()) ) return null;
			if( !context.asString("aud").equals(clientId()) || (context.asLong("exp")*1000) < System.currentTimeMillis() ) return null;

			String sub = context.asString(subjectClaim());
			if( sub.isBlank() ) return null;
			String login = context.asString(loginClaim());
			String name = context.asString(nameClaim());
			
			// only a subject already bound by this provider links an existing user: the claims are written by the
			// identity provider, so matching a local id, login or email would let it choose the account
			Data reverse = Manager.of(Vault.class).get(Manager.of(Security.class).hash(id() + "." + sub), this);
			User.Type bound = reverse == null || reverse.isEmpty() ? null
				: Registry.of(User.class).get((u) -> reverse.asString("user").equals(u.id()));
			if( existing == null ) existing = bound;
			// a subject bound to an account is never moved to another one
			else if( bound != null && bound != existing )
				throw new IllegalStateException("This sign-in is already bound to another account");
			// claims of the platform issuer are verified with the platform key when the token is checked, and their
			// subject is the id of a local user: there the subject names the account, which the platform itself chose
			if( existing == null && Common.OP_ISSUER_URL.equals(issuer()) )
				existing = Registry.of(User.class).get((u) -> sub.equals(u.id()));
			
			if( existing != null )
			{
				// associate to existing user
				Data bind = privateData(existing);
				if( bind == null || !bind.isList(BOUND_SUBJECTS) ) bind = Data.map().put(BOUND_SUBJECTS, Data.list());
				for( Data b : bind.get(BOUND_SUBJECTS) )
					if( b.asString().equals(sub) )
						return existing;

				bind.get(BOUND_SUBJECTS).add(sub);
				privateData(existing, bind);
				
				// reverse bind
				Manager.of(Vault.class).set(Manager.of(Security.class).hash(id() + "." + sub), Data.map().put("user", existing.id()), this);
				return existing;
			}
			else
			{
				// create the user, named after its login: a sign-in whose login is the name of another user is refused,
				// that account must link this provider explicitly
				String candidate = (login.isBlank() ? sub : login).strip();
				if( Registry.of(User.class).get(candidate) != null )
					throw new IllegalStateException("An account already has the login " + candidate);
				try
				{
					existing = Factory.of(User.class).get(User.class).create(Data.map()
						.put("name", candidate)
						.put("parameters", Data.map()
							.put("display_name", name.isBlank() ? null : name)
							.put("active", true)));
				}
				catch(IllegalArgumentException e)
				{
					// the login was taken in the meantime: the same refusal as above
					if( Registry.of(User.class).get(candidate) != null )
						throw new IllegalStateException("An account already has the login " + candidate);
					throw e;
				}
				// bind him
				privateData(existing, Data.map().put(BOUND_SUBJECTS, Data.list().add(sub)));
				// reverse bind
				Manager.of(Vault.class).set(Manager.of(Security.class).hash(id() + "." + sub), Data.map().put("user", existing.id()), this);
				
				return existing;
			}
		}
		
		/**
		 * Reconciles the user's group memberships and attributes against this provider's configuration and the
		 * claims of the current login. The user is placed into every {@code default_groups} entry and into every
		 * mapped group whose external value appears in the {@link #groupClaim()} claim. Provider-managed groups
		 * (the default groups plus every group named in the mapping) that are no longer granted by the claims
		 * are removed. Groups assigned by any other means are left untouched, so local grants are never lost.
		 *
		 * <p>Roles follow from group membership (see {@link Group}), so this is also how role assignment and
		 * revocation propagate from the identity provider on each login.</p>
		 *
		 * <p>Every attribute named in the {@link #attributeMapping()} is owned by this provider on the same
		 * terms: it is written from its claim when that claim is present and removed when it is absent.
		 * Attributes that are not mapped are never touched.</p>
		 * @param user the user to reconcile, typically the result of {@link #join(Data, User.Type)}
		 * @param claims the verified claims of the current login, as returned by {@link #claims(Data, String)}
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

			// mapped attributes follow the claims: written when present, dropped when absent, then set on the user
			Data attributes = user.attributes();
			if( attributes == null || !attributes.isMap() ) return;
			for( Map.Entry<String, Data> a : attributeMapping().entrySet() )
			{
				String attribute = a.getKey();
				String source = a.getValue().asString();
				if( attribute == null || attribute.isBlank() || source.isBlank() ) continue;

				Data value = claims == null ? null : claims.get(source);
				if( value == null || value.isNull() ) attributes.remove(attribute);
				else attributes.put(attribute, value);
			}
			user.parameter("attributes", attributes);
		}

		public synchronized void leave(User.Type user)
		{
			if( user == null ) return;
			Data p = privateData(user);
			if( p == null || p.isEmpty() ) return;
			
			privateData(user, null);
			for( Data sub : p.get(BOUND_SUBJECTS) )
				Manager.of(Vault.class).remove(Manager.of(Security.class).hash(id() + "." + sub.asString()), this);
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
			.description("Delegates the authentication to an OIDC Identity Provider through its login redirect. On the first login, a user is created and bound to this provider. A sign-in whose login is already the login of another account is refused: that account must link this provider.")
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
			.add(new Parameter("scopes")
				.summary("Scopes")
				.description("The space-separated scopes requested at the authorization endpoint. Defaults to 'openid email profile'. "
					+ "A provider only releases the claims covered by the granted scopes, so a mapping that reads a claim outside the standard profile normally needs its scope added here. Must contain 'openid'.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("openid email profile")
				.validator((v) ->
				{
					String s = v == null ? "" : v.asString();
					if( s.isBlank() ) return true;
					for( String scope : s.split(" ") )
						if( scope.equals("openid") ) return true;
					return false;
				}))
			.add(new Parameter("subject_claim")
				.summary("Subject claim")
				.description("The name of the claim (in the id_token or userinfo) that permanently identifies the user at the provider and is bound to a local user. Defaults to 'sub'. "
					+ "Caution: changing this on a provider that already has users invalidates their existing bindings: their next sign-in is no longer linked to their account. It is refused while their login is the name of that account, otherwise it creates a new account.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("sub"))
			.add(new Parameter("login_claim")
				.summary("Login claim")
				.description("The name of the claim used as the login of users created by this provider. Defaults to 'email'.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("email"))
			.add(new Parameter("name_claim")
				.summary("Name claim")
				.description("The name of the claim used as the friendly name of users created by this provider. Defaults to 'name'.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("name"))
			.add(new Parameter("attribute_mapping")
				.summary("Attribute mapping")
				.description("Maps local user attributes to the claims that feed them, as a data map of attribute name to claim name, for example {\"firstname\":\"given_name\",\"lastname\":\"family_name\"}. "
					+ "Mapped attributes are reconciled on every login: the value is written when the claim is present and removed when it is absent. Attributes that are not mapped are never touched.")
				.rule(Parameter.Rule.JSON_MAP)
				.format(Parameter.Format.JSON)
				.optional(true))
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
