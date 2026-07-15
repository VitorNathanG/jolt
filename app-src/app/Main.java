package app;

import jolt.api.Component;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.api.Ids;
import jolt.api.Registry;
import service.*;

/** Reloadable HTTP router and dashboard. The listening socket lives in Jolt. */
public class Main implements Component {
    private static final String DASHBOARD = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
            <title>Jolt Live HTTP</title>
            <style>
              :root{color-scheme:dark;font-family:ui-monospace,SFMono-Regular,monospace;background:#080b12;color:#e9f2ff}
              body{max-width:900px;margin:8vh auto;padding:0 24px;background:radial-gradient(circle at top,#17213b 0,#080b12 55%)}
              h1{font-size:clamp(2.2rem,8vw,5.4rem);margin:0;color:#82ffb4;text-shadow:0 0 30px #27ff7760}
              .tag{color:#86a5d9}.controls{display:flex;gap:10px;margin:28px 0}input,button{font:inherit;padding:12px 16px;border-radius:9px;border:1px solid #385078;background:#111827;color:white}button{background:#82ffb4;color:#07110b;font-weight:800;cursor:pointer}
              #message{font-size:1.5rem;min-height:2em}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px}.card{padding:16px;border:1px solid #263653;background:#0d1422cc;border-radius:12px}.value{font-size:1.5rem;color:#82ffb4}.ids{margin-top:16px;color:#86a5d9;font-size:.85rem;word-break:break-all}code{color:#ffca80}
            </style></head><body>
            <div class="tag">DAG-SCOPED HOT RELOAD · LIVE STATE</div><h1>JOLT/HTTP</h1>
            <p>Hit the API while editing Java. The socket and durable state stay alive.</p>
            <div class="controls"><input id="name" value="Ada" aria-label="visitor"><button id="hit">SEND REQUEST</button></div>
            <div id="message">Ready.</div><div class="grid" id="grid"></div><div class="ids" id="ids"></div>
            <script>
              const name=document.querySelector('#name'), message=document.querySelector('#message'), grid=document.querySelector('#grid'), ids=document.querySelector('#ids');
              async function load(hit=false){const path=hit?'/api/greet':'/api/stats';const r=await fetch(path+'?name='+encodeURIComponent(name.value));const d=await r.json();message.textContent=d.message+'  ['+d.rule+']';grid.innerHTML=['version','requests','visits','score','visitors','uptime_ms'].map(k=>`<div class="card"><div>${k}</div><div class="value">${d[k]}</div></div>`).join('');ids.textContent=`app@${d.instances.app}  service@${d.instances.service}  core@${d.instances.core}`}
              document.querySelector('#hit').onclick=()=>load(true); setInterval(()=>load(false),1); load(false);
            </script></body></html>
            """;

    private final String id = Ids.shortId(this);
    private service.Main service;

    @Override
    public void init(Registry r) { service = (service.Main) r.get("service"); }

    @Override
    public HttpResponse handle(HttpRequest request) {
        if (!request.method().equals("GET") && !request.method().equals("HEAD"))
            return HttpResponse.text(405, "method not allowed\n");
        String name = request.query("name", "world");
        return switch (request.path()) {
            case "/" -> HttpResponse.html(DASHBOARD);
            case "/api/greet" -> HttpResponse.json(service.greetJson(name, id));
            case "/api/stats" -> HttpResponse.json(service.statsJson(name, id));
            case "/health" -> HttpResponse.json("{\"status\":\"up\"}");
            default -> HttpResponse.text(404, "not found\n");
        };
    }
}
