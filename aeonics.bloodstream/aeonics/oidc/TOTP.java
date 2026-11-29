package aeonics.oidc;

import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.entity.security.Multifactor;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.http.Endpoint.Rest;
import aeonics.template.Parameter;
import aeonics.util.StringUtils;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Security;

@SuppressWarnings("unused")
public class TOTP 
{
	private TOTP() { /* no instances */ }
	
	/**
	 * The entity type of the TOTP multifactor providers: whichever implementation is registered for it
	 */
	private static final String TYPE = StringUtils.toLowerCase(Multifactor.TOTP.class);
	
	/**
	 * The TOTP multifactor provider these endpoints enroll with, or null if there is none
	 */
	private static Multifactor.Type provider()
	{
		for( Multifactor.Type m : Registry.of(Multifactor.class) )
			if( m.type().equals(TYPE) )
				return m;
		return null;
	}

	private static final Endpoint.Rest.Type generate = new Endpoint.Rest() { }
		.template()
		.summary("Generate TOTP parameters")
		.description("This endpoint generates randomized TOTP parameters but does not activate them. You should call the register endpoint with the same parameters and a valid code to enroll.")
		.add(new Parameter("code")
			.summary("Authentication code")
			.description("Instead of providing a direct authentication, this endpoint can be called with a temporary authentication code to enroll the user with TOTP.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( !params.isEmpty("code") )
			{
				Data data = Common.Code.get(params.asString("code"));
				if( data == null )
					throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
				user = Registry.of(User.class).get(data.asString("otp_user"));
				if( user == null )
				{
					Common.Code.remove(params.asString("code"));
					throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
				}
			}
			
			if( user == User.ANONYMOUS || user == User.SYSTEM )
				throw new HttpException(403, Data.map().put("error", "invalid_request").put("error_description", "Invalid user"));
			
			// a user enrolls once per type of second factor
			Multifactor.Type m = provider();
			if( m == null )
				throw new HttpException(500, Data.map().put("error", "server_error").put("error_description", "Multifactor provider not available"));
			if( Multifactor.enrolled(user, m.type()) )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Already enrolled"));
			
			return m.generate(user, null);
		})
		.url("/oauth/otp/generate")
		.method("POST")
		;
		
	private static final Endpoint.Rest.Type register = new Endpoint.Rest() { }
		.template()
		.summary("Enroll with TOTP")
		.description("This endpoint can be used to enable TOTP for the current user using the provided parameters. You must also provide a valid TOTP code to match the provided parameters.")
		.add(new Parameter("code")
			.summary("Authentication code")
			.description("Instead of providing a direct authentication, this endpoint can be called with a temporary authentication code to enroll the user with TOTP.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("period")
			.summary("Time period")
			.description("The time window validity for the code in seconds. Usually 30 seconds.")
			.optional(false)
			.rule(Parameter.Rule.DIGIT)
			.format(Parameter.Format.NUMBER))
		.add(new Parameter("digits")
			.summary("Number of digits")
			.description("The length of the code. Usually 6 digits.")
			.optional(false)
			.rule(Parameter.Rule.DIGIT)
			.format(Parameter.Format.NUMBER))
		.add(new Parameter("algorithm")
			.summary("Hash algorithm")
			.description("The name of the hash algorithm. Usually \"SHA1\".")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("secret")
			.summary("Secret key")
			.description("The random secret key in base32 format.")
			.optional(false)
			.format(Parameter.Format.TEXT))
		.add(new Parameter("check")
			.summary("Code check")
			.description("The second factor proof for the provided parameters to ensure proper enrollment, a map such as {\"code\": \"123456\"} for a valid code generated with them.")
			.optional(false)
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP))
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( !params.isEmpty("code") )
			{
				Data data = Common.Code.get(params.asString("code"));
				if( data == null )
					throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
				user = Registry.of(User.class).get(data.asString("otp_user"));
				if( user == null )
				{
					Common.Code.remove(params.asString("code"));
					throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
				}
			}
			
			if( user == User.ANONYMOUS || user == User.SYSTEM )
				throw new HttpException(403, Data.map().put("error", "invalid_request").put("error_description", "Invalid user"));
			
			// a user enrolls once per type of second factor
			Multifactor.Type m = provider();
			if( m != null )
			{
				// checked and enrolled in one step: two enrolments at once cannot both pass
				synchronized(user.lock())
				{
					if( Multifactor.enrolled(user, m.type()) )
						throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Already enrolled"));
					
					if( !m.blank(user, Data.map().put("secret", params.asString("secret")), params.get("check")) )
						throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid verification code"));
					
					m.enroll(user, Data.map().put("secret", params.asString("secret")));
					return Data.empty();
				}
			}
			
			throw new HttpException(500, Data.map().put("error", "server_error").put("error_description", "Multifactor provider not available"));
		})
		.url("/oauth/otp/register")
		.method("POST")
		;
	
	private static final Endpoint.Rest.Type unregister = new Endpoint.Rest() { }
		.template()
		.summary("Unregister from TOTP")
		.description("This endpoint can be used to disable TOTP for the current user.")
		.add(new Parameter("mfa")
			.summary("Second factor")
			.description("The proof of any second factor of the user, a map such as {\"code\": \"123456\"} for its current code, required as a proof of ownership when the user is enrolled with TOTP.")
			.optional(true)
			.format(Parameter.Format.JSON)
			.rule(Parameter.Rule.JSON_MAP))
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( user == User.ANONYMOUS || user == User.SYSTEM )
				throw new HttpException(403, Data.map().put("error", "invalid_request").put("error_description", "Invalid user"));
			
			// this opt-out removes the TOTP factors only, and is a no-op when the user is enrolled with none
			List<Multifactor.Type> totp = new ArrayList<Multifactor.Type>();
			for( Multifactor.Type m : Registry.of(Multifactor.class) )
				if( m.type().equals(TYPE) && m.enrolled(user) )
					totp.add(m);
			if( totp.isEmpty() ) return null;
			if( !Manager.of(Security.class).confirm(user, params.get("mfa")) )
				throw new HttpException(403, Data.map().put("error", "invalid_request").put("error_description", "OTP code mismatch"));
			for( Multifactor.Type m : totp )
				m.forget(user);
			
			return null;
		})
		.url("/oauth/otp/unregister")
		.method("POST")
		;
	
	private static final Endpoint.Rest.Type exists = new Endpoint.Rest() { }
		.template()
		.summary("Check for TOTP")
		.description("This endpoint can be used to check if the current user has enrolled with TOTP.")
		.add(new Parameter("code")
			.summary("Authentication code")
			.description("Instead of providing a direct authentication, this endpoint can be called with a temporary authentication code to check if the target user has enrolled with TOTP.")
			.optional(true)
			.format(Parameter.Format.TEXT))
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			if( !request.metadata().asBool("tls") )
				throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "This endpoint must be called using a secure TLS connection."));
			
			if( !params.isEmpty("code") )
			{
				Data data = Common.Code.get(params.asString("code"));
				if( data == null )
					throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
				user = Registry.of(User.class).get(data.asString("otp_user"));
				if( user == null )
					user = Manager.of(Security.class).populate(data.asString("otp_user"));
				if( user == null )
				{
					Common.Code.remove(params.asString("code"));
					throw new HttpException(400, Data.map().put("error", "invalid_request").put("error_description", "Invalid code"));
				}
			}
			
			return Data.map().put("exists", Multifactor.enrolled(user));
		})
		.url("/oauth/otp/exists")
		.method("GET")
		;
	
	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
}
