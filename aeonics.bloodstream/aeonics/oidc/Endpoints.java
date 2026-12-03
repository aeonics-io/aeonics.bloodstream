package aeonics.oidc;

import aeonics.data.Data;
import aeonics.entity.Registry;
import aeonics.entity.security.Provider;
import aeonics.http.Endpoint;
import aeonics.http.Endpoint.Rest;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Manager;
import aeonics.manager.Security;
import aeonics.template.Parameter;

@SuppressWarnings("unused")
public class Endpoints
{
	private Endpoints() { /* no instances */ }
	
	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
	
	
	private static final Endpoint.Rest.Type local = new Endpoint.Rest() { }
		.template()
		.summary("Returns the id of the local identity provider")
		.description("This endpoint returns the id of the local identity provider.")
		.create()
		.<Rest.Type>cast()
		.process((parameters) ->
		{
			Provider.Type provider = Registry.of(Provider.class).get(Manager.of(Config.class).get(Security.class, "local.provider").asString());
			// the endpoint is public: a misconfiguration is answered, not logged on every call
			if( !(provider instanceof Provider.Remote) )
				throw new HttpException(500, "The local identity provider is not configured");
			return Data.map()
				.put("id", provider.id())
				.put("name", provider.name())
				.put("login_redirect", ((Provider.Remote)provider).loginPageRedirectUrl());
		})
		.url("/oidc/local")
		.method("GET")
		;
	
	private static final Endpoint.Rest.Type providers = new Endpoint.Rest() { }
		.template()
		.summary("Lists the active authentication providers")
		.description("This endpoint returns the list of active authentication providers. It answers callers that are not signed in, "
			+ "so it never depends on a user: it tells neither which logins exist nor which providers they are bound to.")
		.add(new Parameter("force").optional(true).min(1).max(100)
			.summary("Forced provider")
			.description("If this parameter is specified, it forces to return only the specified provider.")
			.format(Parameter.Format.TEXT)
			)
		.create()
		.<Rest.Type>cast()
		.process((parameters) ->
		{
			Data list = Data.list();
			
			boolean allProviders = parameters.isEmpty("force");
			
			for( Provider.Type p : Registry.of(Provider.class) )
			{
				if( p.valueOf("active").asBool() && (allProviders || p.id().equals(parameters.asString("force"))) )
				{
					list.add(Data.map()
						.put("id", p.id())
						.put("name", p.name())
						.put("login_redirect", p instanceof Provider.Remote ? ((Provider.Remote)p).loginPageRedirectUrl() : null)
						.put("type", Common.providerType(p)));
				}
			}
			
			return list;
		})
		.url("/oidc/providers")
		.method("GET")
		;
}
