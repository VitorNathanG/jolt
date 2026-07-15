package web;

import greeting.GreetingService;
import jolt.api.Controller;
import jolt.api.Get;
import jolt.api.HttpRequest;
import jolt.api.HttpResponse;
import jolt.api.Ids;

/** HTTP routes; the processor turns these annotations into direct method references. */
@Controller
public final class DashboardController {
    private static final String DASHBOARD = """
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
            <title>Jolt Live HTTP</title>
            <style>
              :root{color-scheme:dark;font-family:ui-monospace,SFMono-Regular,monospace;background:#080b12;color:#e9f2ff}
              body{max-width:900px;margin:8vh auto;padding:0 24px;background:radial-gradient(circle at top,#17213b 0,#080b12 55%)}
              h1{font-size:clamp(2.2rem,8vw,5.4rem);margin:0;color:#82ffb4;text-shadow:0 0 30px #27ff7760}
              .tag{color:#86a5d9}.controls{display:flex;gap:10px;margin:28px 0}input,button{font:inherit;padding:12px 16px;border-radius:9px;border:1px solid #385078;background:#111827;color:white}button{background:#82ffb4;color:#07110b;font-weight:800;cursor:pointer}
              #message{font-size:1.5rem;min-height:2em}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px}.card{padding:16px;border:1px solid #263653;background:#0d1422cc;border-radius:12px}.value{font-size:1.5rem;color:#82ffb4}.ids{margin-top:16px;color:#86a5d9;font-size:.85rem;word-break:break-all}
            </style></head><body>
            <div class="tag">COMPILE-TIME DI · DAG-SCOPED HOT RELOAD</div><h1>JOLT/HTTP</h1>
            <p>Typed Java services, generated wiring, stable socket, live state.</p>
            <div class="controls"><input id="name" value="Ada" aria-label="visitor"><button id="hit">SEND REQUEST</button></div>
            <div id="message">Ready.</div><div class="grid" id="grid"></div><div class="ids" id="ids"></div>
            <script>
              const name=document.querySelector('#name'), message=document.querySelector('#message'), grid=document.querySelector('#grid'), ids=document.querySelector('#ids');
              async function load(hit=false){const path=hit?'/api/greet':'/api/stats';const r=await fetch(path+'?name='+encodeURIComponent(name.value));const d=await r.json();message.textContent=d.message+'  ['+d.rule+']';grid.innerHTML=['version','requests','visits','score','visitors','uptime_ms'].map(k=>`<div class="card"><div>${k}</div><div class="value">${d[k]}</div></div>`).join('');ids.textContent=`web@${d.instances.web}  greeting@${d.instances.greeting}  state@${d.instances.state}`}
              document.querySelector('#hit').onclick=()=>load(true); setInterval(()=>load(false),1); load(false);
            </script></body></html>
            """;

    private final String id = Ids.shortId(this);
    private final GreetingService greetings;

    public DashboardController(GreetingService greetings) { this.greetings = greetings; }

    @Get("/")
    public HttpResponse dashboard() { return HttpResponse.html(DASHBOARD); }

    @Get("/api/greet")
    public HttpResponse greet(HttpRequest request) {
        return HttpResponse.json(greetings.greetJson(request.query("name", "world"), id));
    }

    @Get("/api/stats")
    public HttpResponse stats(HttpRequest request) {
        return HttpResponse.json(greetings.statsJson(request.query("name", "world"), id));
    }

    @Get("/health")
    public HttpResponse health() { return HttpResponse.json("{\"status\":\"up\"}"); }
}
