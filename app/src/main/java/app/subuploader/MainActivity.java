package app.subuploader;

import android.app.*;
import android.os.*;
import android.content.*;
import android.graphics.Color;
import android.view.*;
import android.view.WindowInsets;
import android.widget.*;
import android.security.keystore.*;
import androidx.work.*;
import org.json.*;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import java.util.*;
import java.util.concurrent.*;

public class MainActivity extends Activity {
 final ExecutorService executor=Executors.newSingleThreadExecutor();
 LinearLayout root,list; EditText address,username,password,uas; TextView status; Button modeButton; boolean cfMode=false;
 String base="",session=""; boolean working=false;
 android.content.SharedPreferences prefs;
 static final int LIMIT=8*1024*1024;
 @Override public void onCreate(Bundle b){super.onCreate(b);prefs=getSharedPreferences("settings",MODE_PRIVATE);getWindow().setStatusBarColor(Color.rgb(15,17,21));getWindow().setNavigationBarColor(Color.rgb(15,17,21));if(Build.VERSION.SDK_INT>=30)getWindow().setDecorFitsSystemWindows(true);build();startRequestWatcher();autoRestoreSession();}
 void build(){
  ScrollView scroll=new ScrollView(this);root=new LinearLayout(this);root.setOrientation(1);root.setPadding(24,24,24,24);scroll.addView(root);setContentView(scroll);scroll.setOnApplyWindowInsetsListener((view,insets)->{int top=0,bottom=0;if(Build.VERSION.SDK_INT>=23){top=insets.getSystemWindowInsetTop();bottom=insets.getSystemWindowInsetBottom();}root.setPadding(24,top+24,24,bottom+24);return insets;});scroll.requestApplyInsets();
  text(root,"订阅上传助手",23);
  text(root,"使用手机当前网络拉取并上传CF。仅手动更新；请求会遵循手机VPN/代理路由。HTTP订阅明文传输，建议使用HTTPS。",13);
  address=input(root,"CF管理地址，例如 https://xxx.workers.dev",prefs.getString("base",""),false);
  username=input(root,"Worker USERNAME",prefs.getString("user",""),false);
  password=input(root,"Worker PASSWORD（已加密保存）",loadSavedPassword(),true);
  button(root,"登录",()->{String bAddress=address.getText().toString(),bUser=username.getText().toString(),bPassword=password.getText().toString();runTask(()->{base=validateBase(bAddress);session="";JSONObject reply=api("/login",new JSONObject().put("username",bUser).put("password",bPassword));if(!reply.optBoolean("ok"))throw new Exception("登录失败");saveSession();savePassword(bPassword);prefs.edit().putString("base",base).putString("user",bUser).apply();JSONArray data=sourceList();ui(()->{password.setText("");render(data);});return "登录成功";});});
  uas=input(root,"候选UA，每行一个",prefs.getString("uas","mihomo\nclash-verge/v2.3.5\nclash.meta\nclash"),false);uas.setSingleLine(false);uas.setMinLines(3);
  button(root,"保存UA列表（本手机使用）",()->prefs.edit().putString("uas",uas.getText().toString()).apply());
  button(root,"恢复登录并刷新来源",()->{String bAddress=address.getText().toString();runTask(()->{base=validateBase(bAddress);session=loadSession();JSONObject pending=api("/api/mobile/pending",null);JSONArray data=sourceList();boolean due=pending.optBoolean("pending",false)||prefs.getBoolean("cfCheckDue",false);prefs.edit().putBoolean("cfCheckDue",false).apply();if(due){String uaText=uas.getText().toString();for(int i=0;i<data.length();i++){try{update(data.getJSONObject(i),uaText);}catch(Exception ignored){}}data=sourceList();}final JSONArray renderData=data;ui(()->render(renderData));return due?"检测到CF订阅请求，已尝试手机更新":"已读取来源";});});
  modeButton=new Button(this);modeButton.setText("管理CF订阅");root.addView(modeButton);modeButton.setOnClickListener(v->{if(cfMode)showMobileMode();else showCFMode();});
  button(root,"添加订阅",this::addUnifiedDialog);
  button(root,"更新全部",()->{String uaText=uas.getText().toString();runTask(()->{JSONArray sources=sourceList();int ok=0;StringBuilder errors=new StringBuilder();for(int i=0;i<sources.length();i++){JSONObject source=sources.getJSONObject(i);try{update(source,uaText);ok++;}catch(Exception e){errors.append(source.optString("prefix")).append("：").append(e.getMessage()).append('\n');}}JSONArray data=sourceList();ui(()->render(data));return "完成 "+ok+"/"+sources.length()+"\n"+errors;});});
  status=text(root,"填写CF地址和Worker登录信息。机场密码不需要填写在这里。",13);status.setTextIsSelectable(true);
  list=new LinearLayout(this);list.setOrientation(1);root.addView(list);
 }
 String validateBase(String raw)throws Exception{URI u=new URI(raw.trim());if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getRawUserInfo()!=null||u.getRawQuery()!=null||u.getRawFragment()!=null||!(u.getPath()==null||u.getPath().isEmpty()||u.getPath().equals("/")))throw new Exception("CF地址须为HTTPS根地址，不带/mobile或/sub路径");return u.getScheme()+"://"+u.getRawAuthority();}
 TextView text(LinearLayout box,String value,int size){TextView v=new TextView(this);v.setText(value);v.setTextSize(size);v.setPadding(0,10,0,10);box.addView(v);return v;}
 EditText input(LinearLayout box,String hint,String value,boolean secret){EditText e=new EditText(this);e.setHint(hint);e.setText(value);e.setTextSize(14);e.setSingleLine(true);if(secret)e.setInputType(129);box.addView(e,new LinearLayout.LayoutParams(-1,-2));return e;}
 void button(LinearLayout box,String label,Runnable action){Button b=new Button(this);b.setText(label);box.addView(b);b.setOnClickListener(v->action.run());}
 void ui(Runnable task){runOnUiThread(()->{if(!isFinishing()&&!isDestroyed())task.run();});}
 interface Job{String perform()throws Exception;}
 void runTask(Job job){if(working){status.setText("正在执行，请稍候");return;}working=true;status.setText("处理中…");executor.execute(()->{try{String result=job.perform();ui(()->status.setText(result));}catch(Exception e){ui(()->status.setText("失败："+safeError(e)));}finally{ui(()->working=false);}});}
 String safeError(Exception e){if(e instanceof java.net.SocketTimeoutException)return "网络请求超时";if(e instanceof javax.net.ssl.SSLException)return "TLS证书或握手失败（不自动跳过验证）";if(e instanceof UnknownHostException)return "域名解析失败";if(e instanceof java.net.ConnectException)return "无法连接服务器";if(e instanceof IndexOutOfBoundsException)return "订阅内容格式异常，已跳过此候选UA";String msg=e.getMessage();if(msg!=null&&!msg.contains("://")&&msg.length()<240)return msg;return e.getClass().getSimpleName();}
 JSONArray sourceList()throws Exception{return api("/api/mobile/list",null).getJSONArray("sources");}
 void render(JSONArray sources){list.removeAllViews();for(int i=0;i<sources.length();i++){try{JSONObject source=sources.getJSONObject(i);LinearLayout card=new LinearLayout(this);card.setOrientation(1);card.setPadding(16,12,16,12);card.setBackgroundColor(Color.rgb(35,40,48));LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,16,0,0);list.addView(card,p);String host=URI.create(source.getString("url")).getHost();text(card,source.optString("prefix")+" · "+host,17);text(card,"快照节点："+source.optInt("nodeCount")+"；上传时间："+(source.optLong("uploadedAt")>0?formatDate(source.optLong("uploadedAt")):"尚未上传"),12);
 JSONObject t=source.optJSONObject("traffic");ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);bar.setMax(1000);card.addView(bar);if(t!=null&&t.optDouble("total")>0&&!t.isNull("used")){double total=t.optDouble("total"),used=t.optDouble("used");bar.setProgress((int)Math.min(1000,Math.max(0,used/total*1000)));text(card,bytes(used)+" / "+bytes(total)+String.format(Locale.ROOT,"  %.1f%%",used/total*100),13);text(card,"剩余："+bytes(Math.max(0,total-used)),12);}else text(card,source.optString("trafficIssue","流量数据不完整，可在CF手机页面设置总量"),12);
 button(card,"拉取并上传",()->{String uaText=uas.getText().toString();runTask(()->{String result=update(source,uaText);JSONArray next=sourceList();ui(()->render(next));return result;});});button(card,"修改地址 / 前缀",()->editDialog(source));button(card,"删除",()->new AlertDialog.Builder(this).setMessage("从聚合移除此来源？").setPositiveButton("删除",(d,w)->runTask(()->{api("/api/mobile/delete",new JSONObject().put("id",source.getString("id")));JSONArray next=sourceList();ui(()->render(next));return "已删除";})).setNegativeButton("取消",null).show());}catch(Exception e){text(list,"来源格式异常",13);}}}
 String formatDate(long millis){return new SimpleDateFormat("yyyy年MM月dd日 HH:mm:ss",Locale.CHINA).format(new Date(millis));}
 String bytes(double n){if(n<1099511627776d)return String.format(Locale.ROOT,"%.2f GB",n/1073741824d);return String.format(Locale.ROOT,"%.2f TB",n/1099511627776d);}
 void showMobileMode(){cfMode=false;modeButton.setText("管理CF订阅");runTask(()->{JSONArray data=sourceList();ui(()->render(data));return "已切换到手机订阅";});}
 void showCFMode(){cfMode=true;modeButton.setText("管理手机订阅");runTask(()->{JSONArray entries=apiArray("/api/list");ui(()->renderCFEntries(entries));return "已切换到CF直拉订阅";});}
 void cfSubscriptionsDialog(){showCFMode();}
 JSONObject cfEntry(String stored){try{JSONObject data=new JSONObject(stored);if("mihomo-prefixed-entry-v1".equals(data.optString("kind"))&&data.has("value"))return data;return new JSONObject().put("value",stored).put("prefix","");}catch(Exception ignored){try{return new JSONObject().put("value",stored).put("prefix","");}catch(Exception impossible){return new JSONObject();}}}
void autoRestoreSession(){String savedBase=prefs.getString("base","");if(savedBase.isEmpty()||prefs.getString("session"," ").trim().isEmpty())return;runTask(()->{base=savedBase;session=loadSession();JSONArray data=sourceList();ui(()->render(data));return "已自动恢复登录";});}
 void renderCFEntries(JSONArray entries){list.removeAllViews();TextView head=text(list,"CF直拉订阅",21);head.setPadding(0,10,0,8);for(int i=0;i<entries.length();i++){try{final int index=i;final String stored=entries.optString(i);JSONObject entry=cfEntry(stored);String value=entry.optString("value",stored);String prefix=entry.optString("prefix","");LinearLayout card=new LinearLayout(this);card.setOrientation(1);card.setPadding(16,12,16,12);card.setBackgroundColor(Color.rgb(35,40,48));LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.setMargins(0,12,0,0);list.addView(card,cp);String title=(prefix.isEmpty()?"":prefix+" · ");try{title+=URI.create(value).getHost();}catch(Exception e){title+=value;}text(card,title,18);TextView meta=text(card,"尚未查询CF流量",13);ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);bar.setMax(1000);card.addView(bar);TextView flow=text(card,"",13);TextView remain=text(card,"",13);LinearLayout actions=new LinearLayout(this);actions.setOrientation(1);card.addView(actions);Button refresh=new Button(this);refresh.setText("拉取并上传");Button edit=new Button(this);edit.setText("修改地址 / 前缀");Button del=new Button(this);del.setText("删除");actions.addView(refresh);actions.addView(edit);actions.addView(del);refresh.setOnClickListener(v->runTask(()->{JSONObject log=api("/api/source-log",new JSONObject().put("index",index).put("value",stored).put("refresh",true)).optJSONObject("log");ui(()->meta.setText(log!=null?"转换成功："+log.optInt("converted")+" 个节点":"拉取失败"));return "已请求CF拉取";}));edit.setOnClickListener(v->editCFEntry(index,stored,value,prefix));del.setOnClickListener(v->new AlertDialog.Builder(this).setMessage("从聚合移除此来源？").setPositiveButton("删除",(dialog,which)->runTask(()->{api("/api/delete",new JSONObject().put("index",index).put("value",stored));ui(()->renderCFEntries(removeArrayEntry(entries,index)));return "已删除";})).setNegativeButton("取消",null).show());card.setBackgroundColor(Color.rgb(35,40,48));card.setPadding(16,12,16,12);meta.setTextColor(Color.WHITE);flow.setTextColor(Color.WHITE);remain.setTextColor(Color.WHITE);loadCachedCFTraffic(stored,meta,bar,flow,remain);card.setOnClickListener(v->loadCFDirectTraffic(index,stored,meta,bar,flow,remain)); }catch(Exception e){text(list,"CF来源格式异常",13);}}
}
 JSONArray removeArrayEntry(JSONArray array,int remove){JSONArray out=new JSONArray();try{for(int i=0;i<array.length();i++)if(i!=remove)out.put(array.get(i));}catch(Exception ignored){}return out;}
 String cfTrafficKey(String stored){return "cf-traffic-cache:"+Integer.toHexString(stored.hashCode());}
void applyCFTraffic(JSONObject result,long queriedAt,TextView meta,ProgressBar bar,TextView flow,TextView remain){try{if(result.optBoolean("provided")&&result.optDouble("total")>0&&!result.isNull("used")){double total=result.optDouble("total"),used=result.optDouble("used");bar.setMax(1000);bar.setProgress((int)Math.min(1000,Math.max(0,used/total*1000)));flow.setText(bytes(used)+" / "+bytes(total)+String.format(Locale.ROOT,"  %.1f%%",used/total*100));remain.setText("到期时间："+(result.optLong("expire")>0?formatDate(result.optLong("expire")*1000):"未提供")+"\n查询时间："+formatDate(queriedAt)+"\n剩余："+bytes(Math.max(0,total-used)));meta.setText("");}else{meta.setText("CF未提供完整流量信息");flow.setText("无可用流量响应头");remain.setText("查询时间："+formatDate(queriedAt));}}catch(Exception ignored){meta.setText("CF流量信息显示失败");}}
void loadCachedCFTraffic(String stored,TextView meta,ProgressBar bar,TextView flow,TextView remain){try{String raw=prefs.getString(cfTrafficKey(stored),"");if(raw.isEmpty())return;JSONObject cache=new JSONObject(raw);applyCFTraffic(cache.getJSONObject("data"),cache.optLong("time"),meta,bar,flow,remain);}catch(Exception ignored){}}
void loadCFDirectTraffic(int index,String stored,TextView meta,ProgressBar bar,TextView flow,TextView remain){executor.execute(()->{try{JSONObject request=new JSONObject().put("index",index).put("value",stored);JSONObject result=api("/api/traffic",request);long queriedAt=System.currentTimeMillis();prefs.edit().putString(cfTrafficKey(stored),new JSONObject().put("time",queriedAt).put("data",result).toString()).apply();ui(()->applyCFTraffic(result,queriedAt,meta,bar,flow,remain));}catch(Exception e){ui(()->meta.setText("CF流量查询失败："+safeError(e)));}});}
 void showCFEntries(JSONArray entries){
 LinearLayout box=new LinearLayout(this);box.setOrientation(1);box.setPadding(12,0,12,0);
 TextView head=new TextView(this);head.setText("已读取CF直拉订阅");head.setTextSize(20);head.setPadding(0,8,0,14);box.addView(head);
 for(int i=0;i<entries.length();i++){
  final int index=i;final String stored=entries.optString(i);JSONObject entry=cfEntry(stored);String value=entry.optString("value",stored);String prefix=entry.optString("prefix","");
  LinearLayout card=new LinearLayout(this);card.setOrientation(1);card.setPadding(16,12,16,12);card.setBackgroundColor(Color.rgb(35,40,48));LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.setMargins(0,10,0,0);box.addView(card,cp);
  String title=(prefix.isEmpty()?"":prefix+" · ");try{title+=URI.create(value).getHost();}catch(Exception e){title+=value;}
  text(card,title,18);TextView meta=text(card,"正在读取快照信息…",13);ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);bar.setMax(1000);card.addView(bar);
  TextView flow=text(card,"流量信息读取中…",13);TextView remain=text(card,"",13);
  LinearLayout actions=new LinearLayout(this);actions.setOrientation(1);card.addView(actions);Button refresh=new Button(this);refresh.setText("拉取并上传");Button edit=new Button(this);edit.setText("修改地址 / 前缀");Button del=new Button(this);del.setText("删除");actions.addView(refresh);actions.addView(edit);actions.addView(del);
  Runnable loadInfo=()->executor.execute(()->{try{JSONObject log=api("/api/source-log",new JSONObject().put("index",index).put("value",stored)).optJSONObject("log");JSONObject traffic=api("/api/traffic",new JSONObject().put("index",index).put("value",stored));ui(()->{meta.setText(log!=null?"转换成功："+log.optInt("converted")+" 个节点":"尚未拉取");if(traffic.optBoolean("provided")&&traffic.optDouble("total")>0&&!traffic.isNull("used")){double total=traffic.optDouble("total"),used=traffic.optDouble("used");bar.setProgress((int)Math.min(1000,Math.max(0,used/total*1000)));flow.setText(bytes(used)+" / "+bytes(total)+String.format(Locale.ROOT,"  %.1f%%",used/total*100));remain.setText("剩余："+bytes(Math.max(0,total-used))+"；到期时间："+(traffic.optLong("expire")>0?formatDate(traffic.optLong("expire")*1000):"未提供")+"；查询时间："+formatDate(System.currentTimeMillis()));}else{meta.setText("CF未提供完整 subscription-userinfo");flow.setText("无可用流量响应头");remain.setText("");}});}catch(Exception e){ui(()->meta.setText("CF信息读取失败："+safeError(e)));}});
  loadInfo.run();refresh.setOnClickListener(v->runTask(()->{JSONObject log=api("/api/source-log",new JSONObject().put("index",index).put("value",stored).put("refresh",true)).optJSONObject("log");ui(()->meta.setText(log!=null?"转换成功："+log.optInt("converted")+" 个节点":"拉取失败"));return "已请求CF拉取";}));edit.setOnClickListener(v->editCFEntry(index,stored,value,prefix));del.setOnClickListener(v->runTask(()->{api("/api/delete",new JSONObject().put("index",index).put("value",stored));ui(()->box.removeView(card));return "已删除CF直拉订阅";}));
 }
 EditText add=input(box,"输入远程订阅URL或节点","",false);new AlertDialog.Builder(this).setTitle("CF直拉订阅").setView(box).setNegativeButton("关闭",null).setPositiveButton("添加",(d,w)->{String value=add.getText().toString().trim();if(value.isEmpty())return;runTask(()->{api("/api/add",new JSONObject().put("link",value));return "已添加CF直拉订阅，请重新打开管理";});}).show();
}
void editCFEntry(int index,String stored,String value,String prefix){LinearLayout box=new LinearLayout(this);box.setOrientation(1);box.setPadding(12,0,12,0);EditText address=input(box,"订阅地址或节点",value,false);EditText pre=input(box,"前缀",prefix,false);new AlertDialog.Builder(this).setTitle("修改CF直拉订阅").setView(box).setNegativeButton("取消",null).setPositiveButton("保存",(dialog,which)->{String next=address.getText().toString().trim();if(next.isEmpty())return;runTask(()->{api("/api/delete",new JSONObject().put("index",index).put("value",stored));api("/api/add",new JSONObject().put("link",next).put("prefix",pre.getText().toString().trim()));return "已保存CF直拉订阅，请刷新列表";});}).show();}
 void addUnifiedDialog(){LinearLayout box=new LinearLayout(this);box.setPadding(20,0,20,0);box.setOrientation(1);Spinner mode=new Spinner(this);String[] modes={"手机上传","CF直拉"};mode.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,modes));box.addView(mode);EditText url=input(box,"订阅URL或节点","",false),prefix=input(box,"前缀（可选）","",false);new AlertDialog.Builder(this).setTitle("添加订阅").setView(box).setNegativeButton("取消",null).setPositiveButton("保存",(d,w)->{String u=url.getText().toString().trim(),p=prefix.getText().toString().trim();if(u.isEmpty())return;runTask(()->{if(mode.getSelectedItemPosition()==0){api("/api/mobile/add",new JSONObject().put("url",u).put("prefix",p));JSONArray next=sourceList();ui(()->render(next));return "已添加手机订阅，请拉取上传";}api("/api/add",new JSONObject().put("link",u).put("prefix",p));return "已添加CF直拉订阅，请切换管理CF直拉订阅查看";});}).show();}
 void editDialog(JSONObject source){LinearLayout box=new LinearLayout(this);box.setPadding(20,0,20,0);box.setOrientation(1);EditText url=input(box,"订阅URL",source.optString("url"),false),prefix=input(box,"前缀",source.optString("prefix"),false);new AlertDialog.Builder(this).setTitle("编辑订阅").setView(box).setNegativeButton("取消",null).setPositiveButton("保存",(d,w)->{String u=url.getText().toString(),p=prefix.getText().toString();runTask(()->{JSONObject reply=api("/api/mobile/update",new JSONObject().put("id",source.getString("id")).put("url",u).put("prefix",p));JSONArray next=sourceList();ui(()->render(next));return reply.optString("message","已保存");});}).show();}
 static class Net{int status;String body,info,cookie;}
 Net request(String address,String method,String payload,String ua,boolean cf)throws Exception{
  URL next=new URL(address);if(cf&&!next.toString().startsWith(base+"/"))throw new Exception("CF地址不匹配");
  for(int redirects=0;redirects<=5;redirects++){
   if(!next.getProtocol().equals("https")&&!next.getProtocol().equals("http"))throw new Exception("仅支持HTTP/HTTPS");
   HttpURLConnection c=(HttpURLConnection)next.openConnection();try{
    c.setInstanceFollowRedirects(false);c.setConnectTimeout(15000);c.setReadTimeout(20000);c.setRequestMethod(method);c.setRequestProperty("User-Agent",ua);c.setRequestProperty("Accept","text/plain, text/yaml, application/json, */*");
    if(cf){c.setRequestProperty("Origin",base);if(!session.isEmpty())c.setRequestProperty("Cookie","token="+session);}
    if(payload!=null){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json;charset=utf-8");try(OutputStream out=c.getOutputStream()){out.write(payload.getBytes(StandardCharsets.UTF_8));}}
    int code=c.getResponseCode();if(code>=300&&code<400){String location=c.getHeaderField("Location");if(cf)throw new Exception("CF发生重定向，请填写最终HTTPS根地址");if(location==null)throw new Exception("重定向缺少地址");URL target=new URL(next,location);if(next.getProtocol().equals("https")&&!target.getProtocol().equals("https"))throw new Exception("拒绝HTTPS降级到HTTP");next=target;continue;}
    Net n=new Net();n.status=code;n.info=c.getHeaderField("subscription-userinfo");String set=c.getHeaderField("Set-Cookie");if(cf&&set!=null&&set.startsWith("token="))n.cookie=set.substring(6).split(";",2)[0];InputStream in=code>=400?c.getErrorStream():c.getInputStream();ByteArrayOutputStream data=new ByteArrayOutputStream();if(in!=null)try(InputStream stream=in){byte[] chunk=new byte[8192];int count;while((count=stream.read(chunk))!=-1){if(data.size()+count>LIMIT)throw new Exception("响应超过8MB");data.write(chunk,0,count);}}n.body=data.toString("UTF-8");return n;
   }finally{c.disconnect();}
  }throw new Exception("重定向次数过多");
 }
 JSONArray apiArray(String path)throws Exception{Net n=request(base+path,"GET",null,"SubscriptionUploader/1.0",true);if(n.cookie!=null)session=n.cookie;if(n.status==401)throw new Exception("登录已失效，请重新登录");try{return new JSONArray(n.body);}catch(Exception e){throw new Exception("CF列表接口未返回数组，HTTP "+n.status);}}
 JSONObject api(String path,JSONObject data)throws Exception{Net n=request(base+path,data==null?"GET":"POST",data==null?null:data.toString(),"SubscriptionUploader/1.0",true);if(n.cookie!=null)session=n.cookie;if(n.status==401){session="";throw new Exception("登录已失效，请重新登录");}JSONObject result;try{result=new JSONObject(n.body);}catch(Exception e){throw new Exception("CF接口未返回JSON，HTTP "+n.status);}if(n.status>=400||!result.optBoolean("ok",true))throw new Exception(result.optString("message","CF请求失败，HTTP "+n.status));return result;}
 String update(JSONObject source,String uaText)throws Exception{
  LinkedHashSet<String> candidates=new LinkedHashSet<>();for(String line:uaText.split("\\r?\\n")){String ua=line.trim();if(!ua.isEmpty()){if(ua.length()>1024||ua.contains("\r"))throw new Exception("UA格式无效");candidates.add(ua);}}if(candidates.isEmpty())candidates.add("mihomo");if(candidates.size()>12)throw new Exception("最多12个候选UA");
  String upstream=source.getString("url");URI parsed=new URI(upstream);if(parsed.getRawUserInfo()!=null||!("https".equals(parsed.getScheme())||"http".equals(parsed.getScheme())))throw new Exception("上游地址无效");
  List<JSONObject> best=null;String bestUA="",traffic="";StringBuilder log=new StringBuilder();
  for(String ua:candidates){try{Net n=request(upstream,"GET",null,ua,false);if(n.status!=200){log.append(ua).append("：HTTP ").append(n.status).append('\n');continue;}if(traffic.isEmpty()&&completeHeader(n.info))traffic=n.info;List<JSONObject> nodes=decode(n.body);log.append(ua).append("：解析 ").append(nodes.size()).append(" 个节点\n");if(best==null||nodes.size()>best.size()){best=nodes;bestUA=ua;}if(traffic.isEmpty()&&completeHeader(n.info))traffic=n.info;}catch(Exception e){log.append(ua).append("：").append(safeError(e)).append('\n');}}
  if(best==null||best.isEmpty())throw new Exception("未取得可上传节点；旧快照不变\n候选UA均未解析出有效节点（已尝试YAML/JSON、Base64和分享链接）\n"+log);
  JSONArray list=new JSONArray();for(JSONObject node:best)list.put(node);
  JSONObject reply=api("/api/mobile/upload",new JSONObject().put("id",source.getString("id")).put("sourceURL",upstream).put("content",new JSONObject().put("proxies",list).toString()).put("userinfo",traffic).put("method","manual"));
  return "节点采用UA："+bestUA+"\n"+log+reply.optString("message")+(traffic.isEmpty()?"\n未取得完整流量头，CF将按已设置总量和配置节点名计算。":"\n已上传流量响应头");
 }
 boolean completeHeader(String header){if(header==null)return false;Map<String,Double> fields=new HashMap<>();for(String p:header.split(";")){String[] kv=p.trim().split("=",2);if(kv.length==2)try{fields.put(kv[0].trim().toLowerCase(Locale.ROOT),Double.parseDouble(kv[1].trim()));}catch(Exception ignored){}}return fields.containsKey("upload")&&fields.containsKey("download")&&fields.containsKey("total")&&fields.get("total")>0;}
 List<JSONObject> decode(String raw)throws Exception{
  String original=raw==null?"":raw.trim();
  if(original.startsWith("\uFEFF"))original=original.substring(1).trim();
  List<JSONObject> nodes=new ArrayList<>();
  // Try the response as YAML/JSON first. A malformed YAML branch must not stop fallbacks.
  addConfigNodes(original,nodes);
  if(!nodes.isEmpty())return nodes;
  // Then try Base64, including URL-safe and whitespace-padded subscriptions.
  String decoded="";
  try{
   String compact=original.replaceAll("\\s+","");
   byte[] bytes=android.util.Base64.decode(compact,android.util.Base64.DEFAULT|android.util.Base64.URL_SAFE);
   decoded=new String(bytes,StandardCharsets.UTF_8).trim();
  }catch(Exception ignored){}
  if(!decoded.isEmpty()&&!decoded.equals(original)){
   addConfigNodes(decoded,nodes);
   if(!nodes.isEmpty())return nodes;
   addShareLinks(decoded,nodes);
   if(!nodes.isEmpty())return nodes;
  }
  addShareLinks(original,nodes);
  return nodes;
 }
 void addConfigNodes(String text,List<JSONObject> nodes){
  if(text==null||text.isEmpty())return;
  try{
   LoaderOptions options=new LoaderOptions();options.setAllowDuplicateKeys(false);options.setMaxAliasesForCollections(30);options.setCodePointLimit(LIMIT);
   Yaml yaml=new Yaml(new SafeConstructor(options));Object data=yaml.load(text);
   Object values=data instanceof Map?((Map<?,?>)data).get("proxies"):data;
   if(values instanceof List)for(Object item:(List<?>)values)addMapNode(item,nodes);
  }catch(Exception ignored){}
  // Also handle a stream where the top-level proxies list has flow-map lines.
  if(nodes.isEmpty())for(String line:text.split("\\r?\\n")){String row=line.trim();if(!row.startsWith("-")||!row.contains("type"))continue;try{Object item=new Yaml().load(row.substring(1).trim());addMapNode(item,nodes);}catch(Exception ignored){}}
 }
 void addMapNode(Object item,List<JSONObject> nodes){try{if(!(item instanceof Map))return;JSONObject node=mapObject((Map<?,?>)item);int port=node.optInt("port",0);if(node.has("type")&&node.has("server")&&port>0)nodes.add(node);}catch(Exception ignored){}}
 void addShareLinks(String text,List<JSONObject> nodes){if(text==null)return;for(String line:text.split("\\r?\\n")){String row=line.trim();if(row.isEmpty())continue;try{JSONObject node=parseLink(row);if(node!=null)nodes.add(node);}catch(Exception ignored){}}}
 JSONObject mapObject(Map<?,?> map)throws Exception{JSONObject out=new JSONObject();for(Map.Entry<?,?> entry:map.entrySet()){if(entry.getKey()!=null)out.put(String.valueOf(entry.getKey()),jsonValue(entry.getValue()));}return out;}
 Object jsonValue(Object value)throws Exception{if(value instanceof Map)return mapObject((Map<?,?>)value);if(value instanceof List){JSONArray array=new JSONArray();for(Object item:(List<?>)value)array.put(jsonValue(item));return array;}return value;}
 String dec(String value)throws Exception{return URLDecoder.decode(value==null?"":value.replace("+","%2B"),"UTF-8");}
 JSONObject parseLink(String line)throws Exception{
  if(line.startsWith("ss://"))return parseSS(line);
  if(line.startsWith("vmess://")){String value=line.substring(8).split("#",2)[0];JSONObject d=new JSONObject(new String(android.util.Base64.decode(value,android.util.Base64.DEFAULT|android.util.Base64.URL_SAFE),StandardCharsets.UTF_8));JSONObject n=new JSONObject().put("name",d.optString("ps","vmess")).put("type","vmess").put("server",d.getString("add")).put("port",d.getInt("port")).put("uuid",d.getString("id")).put("alterId",d.optInt("aid")).put("cipher",d.optString("scy","auto")).put("udp",true);if(d.optString("tls").equals("tls")||d.optString("tls").equals("true"))n.put("tls",true);if(d.has("sni"))n.put("servername",d.getString("sni"));for(String k:new String[]{"skip-cert-verify","allowInsecure","insecure"})if(d.has(k)){n.put("skip-cert-verify",flag(d.optString(k)));break;}String net=d.optString("net");if(!net.isEmpty()&&!net.equals("tcp"))n.put("network",net);if(net.equals("ws")){JSONObject ws=new JSONObject().put("path",d.optString("path","/"));if(!d.optString("host").isEmpty())ws.put("headers",new JSONObject().put("Host",d.getString("host")));n.put("ws-opts",ws);}return n;}
  URI u=new URI(line);String type=u.getScheme();if(type==null)return null;if(type.equals("hy2"))type="hysteria2";if(!Arrays.asList("vless","trojan","anytls","hysteria2","tuic").contains(type))return null;
  Map<String,String> q=new HashMap<>();if(u.getRawQuery()!=null)for(String p:u.getRawQuery().split("&")){String[] pair=p.split("=",2);q.put(dec(pair[0]),pair.length>1?dec(pair[1]):"");}String auth=u.getRawUserInfo();if(auth==null||u.getHost()==null)throw new Exception("Invalid URI");String server=u.getHost().replace("[","").replace("]","");JSONObject n=new JSONObject().put("name",u.getRawFragment()==null?type+"-"+server:dec(u.getRawFragment())).put("type",type).put("server",server).put("port",u.getPort()>0?u.getPort():443).put("udp",true);
  if(type.equals("vless"))n.put("uuid",dec(auth));else if(type.equals("tuic")){String[] pair=auth.split(":",2);if(pair.length!=2)throw new Exception("Invalid TUIC");n.put("uuid",dec(pair[0])).put("password",dec(pair[1]));}else n.put("password",dec(auth));
  String sni=q.getOrDefault("sni",q.getOrDefault("peer",""));if(!sni.isEmpty())n.put(type.equals("vless")?"servername":"sni",sni);
  for(String k:new String[]{"skip-cert-verify","insecure","allowInsecure","allow_insecure"})if(q.containsKey(k)){n.put("skip-cert-verify",flag(q.get(k)));break;}
  if(q.containsKey("alpn"))n.put("alpn",new JSONArray(Arrays.asList(q.get("alpn").split(","))));if(type.equals("vless")||type.equals("trojan")){String security=q.getOrDefault("security","");if(type.equals("trojan")||security.equals("tls")||security.equals("reality"))n.put("tls",true);if(q.containsKey("fp"))n.put("client-fingerprint",q.get("fp"));if(q.containsKey("flow"))n.put("flow",q.get("flow"));if(security.equals("reality")){JSONObject r=new JSONObject().put("public-key",q.get("pbk"));if(q.containsKey("sid"))r.put("short-id",q.get("sid"));n.put("reality-opts",r);}String network=q.getOrDefault("type","tcp");if(!network.equals("tcp"))n.put("network",network);if(network.equals("ws")){JSONObject ws=new JSONObject().put("path",q.getOrDefault("path","/"));if(q.containsKey("host"))ws.put("headers",new JSONObject().put("Host",q.get("host")));n.put("ws-opts",ws);}if(network.equals("grpc"))n.put("grpc-opts",new JSONObject().put("grpc-service-name",q.getOrDefault("serviceName","")));}
  if(type.equals("tuic")){for(String[] pair:new String[][]{{"congestion_control","congestion-controller"},{"congestion-controller","congestion-controller"},{"udp_relay_mode","udp-relay-mode"}})if(q.containsKey(pair[0]))n.put(pair[1],q.get(pair[0]));}
  if(type.equals("hysteria2")){if(q.containsKey("obfs"))n.put("obfs",q.get("obfs"));if(q.containsKey("obfs-password"))n.put("obfs-password",q.get("obfs-password"));}return n;
 }
 JSONObject parseSS(String line)throws Exception{
  String body=line.substring(5),name="ss",query="";int hash=body.indexOf('#');if(hash>=0){name=dec(body.substring(hash+1));body=body.substring(0,hash);}int qm=body.indexOf('?');if(qm>=0){query=body.substring(qm+1);body=body.substring(0,qm);}if(query.contains("plugin="))throw new Exception("SS插件分享链接请使用YAML订阅");
  if(!body.contains("@"))body=new String(android.util.Base64.decode(dec(body),android.util.Base64.DEFAULT|android.util.Base64.URL_SAFE),StandardCharsets.UTF_8);
  int at=body.lastIndexOf('@');if(at<0)throw new Exception("Invalid SS");String auth=dec(body.substring(0,at));if(!auth.contains(":"))auth=new String(android.util.Base64.decode(auth,android.util.Base64.DEFAULT|android.util.Base64.URL_SAFE),StandardCharsets.UTF_8);int colon=auth.indexOf(':');if(colon<0)throw new Exception("Invalid SS auth");URI endpoint=new URI("ss://"+body.substring(at+1));return new JSONObject().put("name",name).put("type","ss").put("server",endpoint.getHost().replace("[","").replace("]","")).put("port",endpoint.getPort()).put("cipher",auth.substring(0,colon)).put("password",auth.substring(colon+1)).put("udp",true);
 }
 boolean flag(String s){return Arrays.asList("true","1","yes").contains(s.toLowerCase(Locale.ROOT));}
 javax.crypto.SecretKey key()throws Exception{KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);if(!ks.containsAlias("cf-session")){KeyGenerator gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");gen.init(new KeyGenParameterSpec.Builder("cf-session",KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());gen.generateKey();}return (javax.crypto.SecretKey)ks.getKey("cf-session",null);}
 String loadSavedPassword(){try{String value=prefs.getString("password","");String iv=prefs.getString("passwordIv","");if(value.isEmpty()||iv.isEmpty())return "";Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,android.util.Base64.decode(iv,android.util.Base64.DEFAULT)));return new String(cipher.doFinal(android.util.Base64.decode(value,android.util.Base64.DEFAULT)),StandardCharsets.UTF_8);}catch(Exception e){return "";}}
 void savePassword(String value){try{Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key());String encrypted=android.util.Base64.encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)),android.util.Base64.NO_WRAP);String iv=android.util.Base64.encodeToString(cipher.getIV(),android.util.Base64.NO_WRAP);prefs.edit().putString("password",encrypted).putString("passwordIv",iv).apply();}catch(Exception ignored){}}
 void startRequestWatcher(){Constraints constraints=new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();PeriodicWorkRequest work=new PeriodicWorkRequest.Builder(CfRequestWatcher.class,15,java.util.concurrent.TimeUnit.MINUTES).setConstraints(constraints).build();WorkManager.getInstance(this).enqueueUniquePeriodicWork("cf-subscription-watcher",ExistingPeriodicWorkPolicy.UPDATE,work);}
 public static class CfRequestWatcher extends Worker{
  public CfRequestWatcher(Context context,WorkerParameters params){super(context,params);}
  @Override public Result doWork(){
   // The periodic worker only records that a CF refresh check is due. The Activity
   // performs the authenticated source update when the app is foregrounded.
   getApplicationContext().getSharedPreferences("settings",Context.MODE_PRIVATE).edit().putBoolean("cfCheckDue",true).putLong("cfCheckDueAt",System.currentTimeMillis()).apply();
   return Result.success();
  }
 }
 void saveSession()throws Exception{Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key());String encrypted=android.util.Base64.encodeToString(cipher.doFinal((base+"\n"+session).getBytes(StandardCharsets.UTF_8)),android.util.Base64.NO_WRAP);String iv=android.util.Base64.encodeToString(cipher.getIV(),android.util.Base64.NO_WRAP);prefs.edit().putString("session",encrypted).putString("iv",iv).apply();}
 String loadSession()throws Exception{String value=prefs.getString("session","");if(value.isEmpty())throw new Exception("没有保存的登录，请先登录");Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,android.util.Base64.decode(prefs.getString("iv",""),android.util.Base64.DEFAULT)));String decoded=new String(cipher.doFinal(android.util.Base64.decode(value,android.util.Base64.DEFAULT)),StandardCharsets.UTF_8);String[] parts=decoded.split("\n",2);if(parts.length!=2||!parts[0].equals(base))throw new Exception("地址已改变，请重新登录");return parts[1];}
 @Override public void onDestroy(){super.onDestroy();executor.shutdownNow();}
}
