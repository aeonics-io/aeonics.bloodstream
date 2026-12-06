package aeonics.endpoint.meta;

import java.nio.charset.StandardCharsets;

import aeonics.data.Data;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.http.Endpoint.Rest;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Scheduler;
import aeonics.manager.Snapshot;
import aeonics.template.Parameter;

@SuppressWarnings("unused")
public class Snapshots
{
	private Snapshots() { /* no instances */ }
	
	public static void register()
	{
		// calling this method will force initialization of all private static members
		// all endpoints will be added to the registry automatically
	}
	
	private static final Endpoint.Rest.Type snapshot = new Endpoint.Rest() { }
		.template()
		.summary("Create a system snapshot")
		.description("This endpoint triggers the creation of a system snapshot.")
		.add(new Parameter("name")
			.summary("Name")
			.description("The snapshot name suffix. It may not contain any special characters. The final snapshot name is returned.")
			.format(Parameter.Format.TEXT)
			.rule(Parameter.Rule.ALPHANUM)
			.max(30)
			.optional(true)
			.defaultValue(""))
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			String name = Manager.of(Snapshot.class).create(params.asString("name")).await();
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot {} created by {}", name, user.name());
			return Data.map()
				.put("name", name)
				.put("success", true);
		})
		.url("/api/admin/snapshot/create")
		.method("POST")
		;
	
	private static final Endpoint.Rest.Type latest = new Endpoint.Rest() { }
		.template()
		.summary("Latest snapshot")
		.description("This endpoint returns the name of the latest snapshot.")
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			return Data.map()
				.put("name", Manager.of(Snapshot.class).latest());
		})
		.url("/api/admin/snapshot/latest")
		.method("GET")
		;
		
	private static final Endpoint.Rest.Type all = new Endpoint.Rest() { }
		.template()
		.summary("List snapshots")
		.description("This endpoint returns the list of all snapshots.")
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			return Data.of(Manager.of(Snapshot.class).list());
		})
		.url("/api/admin/snapshot/list")
		.method("GET")
		;
		
	private static final Endpoint.Rest.Type restore = new Endpoint.Rest() { }
		.template()
		.summary("Restore a snapshot")
		.description("This endpoint queues the system snapshot restoration and answers as soon as the request is accepted: it cannot "
			+ "tell whether the restore succeeds. The restore stops the servers while it runs, this one included, and starts them "
			+ "again when it is complete. A restore that fails (an unknown or unreadable snapshot, another restore in progress) "
			+ "changes nothing and is logged.")
		.add(new Parameter("name")
			.summary("Name")
			.description("The snapshot name.")
			.format(Parameter.Format.TEXT)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			String name = params.asString("name");
			// the restore replaces the users: the name is read before it runs
			String by = user.name();
			
			// the restore stops the servers, this one included: it runs once this answer is sent, as the shutdown does
			Manager.of(Scheduler.class).in((time) ->
			{
				try
				{
					Manager.of(Snapshot.class).restore(name);
					Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot {} restore started by {}", name, by);
				}
				// an unknown snapshot is a refusal, any other failure is internal
				catch(IllegalArgumentException e) { Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot {} restore by {} refused: {}", name, by, e.getMessage()); }
				catch(Exception e)
				{
					Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot {} restore by {} failed", name, by);
					Manager.of(Logger.class).warning(Snapshot.class, "Snapshot {} not restored: {}", name, e.getMessage());
				}
			}, 100);
			return Data.map().put("success", true);
		})
		.url("/api/admin/snapshot/restore/{name}")
		.method("POST")
		;
	
	private static final Endpoint.Rest.Type remove = new Endpoint.Rest() { }
		.template()
		.summary("Remove a snapshot")
		.description("This endpoint permanently deletes a snapshot.")
		.add(new Parameter("name")
			.summary("Name")
			.description("The snapshot name.")
			.format(Parameter.Format.TEXT)
			.optional(false))
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			// an unknown or invalid snapshot name is the caller's mistake, any other failure is internal
			try { Manager.of(Snapshot.class).remove(params.asString("name")); }
			catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot {} deleted by {}", params.asString("name"), user.name());
			return Data.map().put("success", true);
		})
		.url("/api/admin/snapshot/{name}")
		.method("DELETE")
		;
	
	private static final Endpoint.Rest.Type upload = new Endpoint.Rest() { }
		.template()
		.summary("Uploads a snapshot")
		.description("This endpoint uploads a snapshot on this system, as downloaded, plain or encrypted with a transfer key. "
			+ "It is stored as this system stores its snapshots, encrypted with its own snapshot key when it has one.")
		.add(new Parameter("zip")
			.summary("Zip file")
			.description("The snapshot content as a zip file.")
			.format(Parameter.Format.OPAQUE)
			.optional(false))
		.add(new Parameter("key")
			.summary("Transfer key")
			.description("The key the snapshot was encrypted with when it was downloaded. Leave empty for a plain snapshot.")
			.format(Parameter.Format.TEXT)
			.optional(true))
		.create()
		.<Rest.Type>cast()
		.process((params, user, request) ->
		{
			byte[] zip = null;
			if( params.isMap("zip") ) zip = params.get("zip").asString("content").getBytes(StandardCharsets.ISO_8859_1);
			else zip = params.asString("zip").getBytes(StandardCharsets.ISO_8859_1);

			try { Manager.of(Snapshot.class).upload(zip, params.asString("key")); }
			// a refused snapshot is explained to the uploader, any other failure is internal and answered with a 500
			catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot uploaded by {}", user.name());
			return Data.map().put("success", true);
		})
		.url("/api/admin/snapshot/upload")
		.method("POST")
		;
	
	private static final Endpoint.Rest.Type download = new Endpoint.Rest() { }
		.template()
		.summary("Download a snapshot")
		.description("This endpoint downloads the specified snapshot as a zip file, encrypted with the given transfer key, "
			+ "or in plain text without one. The snapshot key of this system is never needed nor revealed.")
		.add(new Parameter("name")
			.summary("Name")
			.description("The snapshot name.")
			.format(Parameter.Format.TEXT)
			.optional(false))
		.add(new Parameter("key")
			.summary("Transfer key")
			.description("The key to encrypt the download with, to give again when uploading it. Leave empty for a plain download. "
				+ "Short keys are weak: use a long random value.")
			.format(Parameter.Format.TEXT)
			.optional(true))
		.create()
		.<Rest.Type>cast()
		.process((params, user) ->
		{
			byte[] snapshot = null;
			// an unknown or invalid snapshot name is the caller's mistake, any other failure is internal
			try { snapshot = Manager.of(Snapshot.class).download(params.asString("name"), params.asString("key")); }
			catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
			catch(IllegalStateException e)
			{
				Manager.of(Logger.class).warning(Snapshot.class, "{}", e.getMessage());
				throw e;
			}
			Manager.of(Logger.class).audit(aeonics.manager.Security.class, "Snapshot {} downloaded by {}", params.asString("name"), user.name());
			return Data.map()
				.put("isHttpResponse", true)
				.put("code", 200)
				.put("body", new String(snapshot, StandardCharsets.ISO_8859_1))
				.put("mime", "application/zip");
		})
		// the transfer key travels in the request body, never in the url
		.url("/api/admin/snapshot/download/{name}")
		.method("POST")
		;
}
