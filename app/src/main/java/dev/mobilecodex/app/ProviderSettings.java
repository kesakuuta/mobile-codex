package dev.mobilecodex.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.*;
import static dev.mobilecodex.app.core.Json.*;
import static dev.mobilecodex.app.core.Texts.t;

/** Explicit app-local defaults; never touches account credentials. */
final class ProviderSettings {
    static final List<String> PROVIDERS=List.of("codex","claude","agy","local");
    private static final Set<String> RESERVED=Set.of("codex","claude","gemini","agy","antigravity","local","all","everyone","file","app");
    private final SharedPreferences prefs;
    ProviderSettings(Context context){prefs=context.getSharedPreferences("provider-defaults-v1",0);}
    private JSONObject read(String key){return parse(prefs.getString(key,"{}"));}
    private void write(String key,JSONObject value)throws IOException{
        if(!prefs.edit().putString(key,value.toString()).commit())throw new IOException(t("설정을 저장하지 못했습니다."));
    }
    static String label(String provider){return switch(provider){case "codex"->"Codex";case "claude"->"Claude";case "agy"->"Gemini";case "local"->"Local";default->throw new IllegalArgumentException("Unknown provider");};}
    JSONObject defaults(){return read("defaults");}
    JSONObject preference(String provider){
        if(!PROVIDERS.contains(provider))throw new IllegalArgumentException("Unknown provider");
        JSONObject value=defaults().optJSONObject(provider);
        return value==null?obj("name",label(provider),"alias","","model","","effort","","fastMode",false):value;
    }
    static String bounded(String value,int max)throws IOException{
        String text=value==null?"":value.trim();
        if(text.length()>max||text.codePoints().anyMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT))
            throw new IOException(t("설정 값이 올바르지 않습니다."));
        return text;
    }
    JSONObject saveDefault(JSONObject args)throws Exception{
        String provider=args.getString("provider");
        if(!PROVIDERS.contains(provider))throw new IOException(t("지원하지 않는 에이전트입니다."));
        JSONObject current=preference(provider);
        String name=bounded(args.optString("name",current.optString("name")),40);
        String alias=bounded(args.optString("alias",current.optString("alias")),32).toLowerCase(Locale.ROOT);
        String model=bounded(args.optString("model",current.optString("model")),256);
        String effort=bounded(args.optString("effort",current.optString("effort")),32);
        if(!alias.isBlank()&&(!alias.matches("[a-z][a-z0-9_-]{0,31}")||RESERVED.contains(alias)))
            throw new IOException(t("호출명은 예약어가 아닌 영문 이름으로 입력해 주세요."));
        if(!effort.isBlank()&&!Set.of("none","minimal","low","medium","high","xhigh","max","ultra").contains(effort))
            throw new IOException(t("추론 강도가 올바르지 않습니다."));
        if(provider.equals("local")){if(!model.isBlank())profile(model);effort="";}
        if(model.equals("chatgpt-web:gpt-6-pro"))throw new IOException(t("지원하지 않는 모델입니다."));
        JSONObject all=defaults();
        for(String other:PROVIDERS){JSONObject row=all.optJSONObject(other);
            if(!other.equals(provider)&&!alias.isBlank()&&row!=null&&alias.equalsIgnoreCase(row.optString("alias")))
                throw new IOException(t("이미 사용 중인 호출명입니다."));}
        all.put(provider,obj("name",name.isBlank()?label(provider):name,"alias",alias,"model",model,"effort",effort,
            "fastMode",provider.equals("codex")&&args.optBoolean("fastMode",current.optBoolean("fastMode"))));
        write("defaults",all);return all;
    }

    boolean customConfigured(){return !prefs.getString("custom_base_url","").isBlank()&&!prefs.getString("custom_model","").isBlank()&&!prefs.getString("custom_api_key_enc","").isBlank();}
    String customProviderKeyForRuntime()throws IOException{
        try{
            byte[] packed=Base64.decode(prefs.getString("custom_api_key_enc",""),Base64.NO_WRAP);
            byte[] iv=Arrays.copyOfRange(packed,0,12),ciphertext=Arrays.copyOfRange(packed,12,packed.length);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,secretKey(),new GCMParameterSpec(128,iv));
            return new String(cipher.doFinal(ciphertext),StandardCharsets.UTF_8);
        }catch(Exception e){throw new IOException("Не удалось расшифровать API-ключ. Сохрани его заново.",e);}
    }
    private static SecretKey secretKey()throws Exception{
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        java.security.Key existing=store.getKey("mobile_codex_custom_provider_key",null);
        if(existing instanceof SecretKey)return (SecretKey)existing;
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder("mobile_codex_custom_provider_key",KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }
    private static String encryptKey(String value)throws Exception{
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,secretKey());
        byte[] iv=cipher.getIV(),encrypted=cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        byte[] packed=new byte[iv.length+encrypted.length];System.arraycopy(iv,0,packed,0,iv.length);System.arraycopy(encrypted,0,packed,iv.length,encrypted.length);
        return Base64.encodeToString(packed,Base64.NO_WRAP);
    }
    JSONObject customProvider(){
        return obj("configured",customConfigured(),"name",prefs.getString("custom_name","Custom API"),
            "baseUrl",prefs.getString("custom_base_url",""),"model",prefs.getString("custom_model",""),"models",customModels());
    }
    private static String normalizeBase(String base)throws IOException{
        try{
            URI uri=new URI(base);
            if(uri.getHost()==null||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null||
                !Set.of("https","http").contains(uri.getScheme())||uri.getPort()>65535||
                !(uri.getRawPath()==null||uri.getRawPath().isEmpty()||uri.getRawPath().equals("/")||uri.getRawPath().equals("/v1")))
                throw new IOException("Invalid endpoint");
            return uri.getScheme()+"://"+uri.getAuthority()+((uri.getRawPath()==null||uri.getRawPath().isEmpty()||uri.getRawPath().equals("/"))?"/v1":uri.getRawPath().replaceAll("/$",""));
        }catch(Exception e){throw new IOException("Укажи корректный URL API, например https://api.example.com/v1");}
    }
    /** Unique, trimmed model IDs in alphabetical order; bounded so stored settings stay small. */
    private static JSONArray cleanModels(JSONArray raw){
        TreeMap<String,String> unique=new TreeMap<>();
        for(int i=0;raw!=null&&i<raw.length();i++){
            String id=raw.optString(i,"").trim();
            if(id.isEmpty()||id.length()>256)continue;
            unique.putIfAbsent(id.toLowerCase(Locale.ROOT),id);
            if(unique.size()>=500)break;
        }
        JSONArray out=new JSONArray();for(String id:unique.values())out.put(id);
        return out;
    }
    JSONArray customModels(){
        try{return cleanModels(new JSONArray(prefs.getString("custom_models","[]")));}
        catch(JSONException e){return new JSONArray();}
    }
    private static String readBounded(InputStream stream,int limit)throws IOException{
        if(stream==null)return "";
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int read;
        while((read=stream.read(buffer))>=0){
            if(out.size()+read>limit)throw new IOException("Ответ провайдера слишком большой.");
            out.write(buffer,0,read);
        }
        return new String(out.toByteArray(),StandardCharsets.UTF_8);
    }
    /** Asks the provider for its model list. The key is only sent to the endpoint the user entered. */
    JSONObject fetchCustomModels(JSONObject args)throws Exception{
        String base=normalizeBase(bounded(args.getString("baseUrl"),500));
        String key=bounded(args.optString("apiKey",""),2048);
        if(key.isBlank()){
            if(prefs.getString("custom_api_key_enc","").isBlank())throw new IOException("Укажи API-ключ.");
            key=customProviderKeyForRuntime();
        }
        HttpURLConnection connection=(HttpURLConnection)new URL(base+"/models").openConnection();
        try{
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);connection.setReadTimeout(20000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Authorization","Bearer "+key);
            connection.setRequestProperty("Accept","application/json");
            int code=connection.getResponseCode();
            String body=readBounded(code>=200&&code<300?connection.getInputStream():connection.getErrorStream(),1<<20);
            if(code<200||code>=300){
                String detail=body.replace(key,"***").replaceAll("\\s+"," ").trim();
                if(detail.length()>200)detail=detail.substring(0,200);
                throw new IOException("Провайдер ответил "+code+(detail.isEmpty()?"":": "+detail));
            }
            JSONArray data;
            try{
                JSONObject json=new JSONObject(body);
                data=json.optJSONArray("data");
                if(data==null)data=json.optJSONArray("models");
            }catch(JSONException e){throw new IOException("Ответ провайдера не похож на список моделей.");}
            if(data==null)throw new IOException("Ответ провайдера не содержит список моделей.");
            JSONArray raw=new JSONArray();
            for(int i=0;i<data.length();i++){
                Object item=data.opt(i);
                if(item instanceof JSONObject)raw.put(((JSONObject)item).optString("id",((JSONObject)item).optString("name","")));
                else if(item instanceof String)raw.put(item);
            }
            JSONArray ids=cleanModels(raw);
            if(ids.length()==0)throw new IOException("Провайдер не вернул ни одной модели.");
            return obj("models",ids);
        }finally{connection.disconnect();}
    }
    JSONObject saveCustom(JSONObject args)throws Exception{
        String name=bounded(args.optString("name","Custom API"),40);
        String base=bounded(args.getString("baseUrl"),500);
        String model=bounded(args.getString("model"),256);
        String key=bounded(args.optString("apiKey",""),2048);
        base=normalizeBase(base);
        String encrypted=prefs.getString("custom_api_key_enc","");
        // An empty key field keeps the key that is already stored.
        if(model.isBlank()||(key.isBlank()&&encrypted.isBlank()))throw new IOException("Нужны model ID и API key.");
        if(!key.isBlank()){try{encrypted=encryptKey(key);}catch(Exception e){throw new IOException("Не удалось защитить API-ключ хранилищем Android.",e);}}
        JSONArray models=args.has("models")?cleanModels(args.optJSONArray("models")):customModels();
        boolean listed=false;for(int i=0;i<models.length();i++)if(model.equals(models.optString(i)))listed=true;
        if(!listed){models.put(model);models=cleanModels(models);}
        if(!prefs.edit().putString("custom_name",name.isBlank()?"Custom API":name).putString("custom_base_url",base)
            .putString("custom_model",model).putString("custom_models",models.toString()).putString("custom_api_key_enc",encrypted).commit())throw new IOException("Не удалось сохранить провайдера.");
        return customProvider();
    }
    void configure(File config, Map<String,String> environment)throws IOException{
        if(!customConfigured())return;
        String old=config.isFile()?new String(Files.readAllBytes(config.toPath()),StandardCharsets.UTF_8):"";
        String begin="# MOBILE_CODEX_CUSTOM_PROVIDER_BEGIN",end="# MOBILE_CODEX_CUSTOM_PROVIDER_END";
        int a=old.indexOf(begin),b=a<0?-1:old.indexOf(end,a);
        if(a>=0&&b>=0)old=old.substring(0,a)+old.substring(b+end.length());
        String model=prefs.getString("custom_model","");
        String baseUrl=prefs.getString("custom_base_url","");
        String providerBlock="\\n\\n"+begin+"\\n[model_providers.mobile_custom_api]\\n"+
            "name = "+toml(prefs.getString("custom_name","Custom API"))+"\\n"+
            "base_url = "+toml(baseUrl)+"\\n"+
            "wire_api = \\"responses\\"\\n"+
            "env_key = \\"MOBILE_CODEX_CUSTOM_API_KEY\\"\\n"+
            "requires_openai_auth = false\\n"+
            "supports_websockets = false\\n"+
            customProviderHeaders(baseUrl)+end+"\\n";
        // Root-level selections must precede TOML tables.
        String[] lines=old.split("\n",-1);StringBuilder root=new StringBuilder();StringBuilder rest=new StringBuilder();boolean tables=false;
        for(String line:lines){if(!tables&&line.trim().startsWith("["))tables=true;(tables?rest:root).append(line).append('\n');}
        String rootText=root.toString().replaceAll("(?m)^\s*model_provider\s*=.*(?:\r?\n|$)","")
            .replaceAll("(?m)^\s*model\s*=.*(?:\r?\n|$)","");
        String merged="model = "+toml(model)+"\nmodel_provider = \"mobile_custom_api\"\n"+rootText+rest+providerBlock;
        Files.write(config.toPath(),merged.getBytes(StandardCharsets.UTF_8));
        environment.put("MOBILE_CODEX_CUSTOM_API_KEY",customProviderKeyForRuntime());
    }
    /**
     * XingChi currently gates compatible clients by User-Agent. Keep this
     * override scoped to its official API host; arbitrary custom providers
     * must retain the native Codex User-Agent.
     */
    static String customProviderHeaders(String baseUrl){
        try{
            String host=URI.create(baseUrl).getHost();
            if("api.xingchiapi.com".equalsIgnoreCase(host))
                return "http_headers = { \\"User-Agent\\" = \\"codex_cli_rs/0.177.4\\" }\\n";
        }catch(Exception ignored){ /* Invalid URLs are rejected before configuration is written. */ }
        return "";
    }
    private static String toml(String value){return "\""+value.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r")+"\"";}
    JSONObject delegation(){return obj("enabled",prefs.getBoolean("quota-delegation-enabled",false),"threshold",Math.max(1,Math.min(50,prefs.getInt("quota-delegation-threshold",10))));}
    JSONObject saveDelegation(JSONObject args)throws Exception{
        int threshold=args.getInt("threshold");
        if(threshold<1||threshold>50)throw new IOException(t("자동 위임 기준은 1~50% 사이여야 합니다."));
        if(!prefs.edit().putBoolean("quota-delegation-enabled",args.getBoolean("enabled")).putInt("quota-delegation-threshold",threshold).commit())
            throw new IOException(t("설정을 저장하지 못했습니다."));
        return delegation();
    }
    boolean widgets(){return prefs.getBoolean("widgets",true);}
    void setWidgets(boolean enabled)throws IOException{if(!prefs.edit().putBoolean("widgets",enabled).commit())throw new IOException(t("설정을 저장하지 못했습니다."));}
    static String localBase(String raw)throws IOException{
        try{
            URI uri=new URI(raw.trim());
            String host=uri.getHost(),scheme=uri.getScheme(),path=uri.getRawPath();
            if(scheme==null||!Set.of("http","https").contains(scheme)||host==null||
                !(host.equalsIgnoreCase("localhost")||host.equals("127.0.0.1")||host.equals("[::1]")||host.equals("::1"))||
                uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||
                uri.getPort()==0||uri.getPort()>65535||
                !(path==null||path.isEmpty()||path.equals("/")||path.equals("/v1")||path.equals("/v1/")))throw new IOException("Invalid loopback endpoint");
            String canonical=host.equalsIgnoreCase("localhost")?"localhost":host.contains(":")?"[::1]":"127.0.0.1";
            return scheme+"://"+canonical+(uri.getPort()>0?":"+uri.getPort():"")+"/v1";
        }catch(Exception e){throw new IOException(t("로컬 서버는 localhost 또는 루프백 주소의 /v1 API만 지원합니다."));}
    }
    JSONArray localProfiles(){
        JSONArray rows=read("local").optJSONArray("profiles");return rows==null?new JSONArray():rows;
    }
    JSONObject profile(String key)throws IOException{
        JSONArray rows=localProfiles();for(int i=0;i<rows.length();i++){JSONObject row=rows.optJSONObject(i);if(row!=null&&key.equals(row.optString("key")))return row;}
        throw new IOException(t("등록된 로컬 모델을 찾을 수 없습니다."));
    }
    JSONArray addLocal(JSONObject args)throws Exception{
        String base=localBase(args.getString("baseUrl")),model=bounded(args.getString("model"),256),name=bounded(args.optString("label"),40);
        if(model.isBlank())throw new IOException(t("모델 ID를 입력해 주세요."));
        JSONArray rows=localProfiles();
        if(rows.length()>=24)throw new IOException(t("로컬 모델은 최대 24개까지 등록할 수 있습니다."));
        for(int i=0;i<rows.length();i++){JSONObject row=rows.getJSONObject(i);if(base.equals(row.optString("baseUrl"))&&model.equals(row.optString("model")))throw new IOException(t("이미 등록된 로컬 모델입니다."));}
        rows.put(obj("key",UUID.randomUUID().toString(),"baseUrl",base,"model",model,"label",name.isBlank()?model.substring(0,Math.min(40,model.length())):name));
        write("local",obj("profiles",rows));return rows;
    }
    JSONArray removeLocal(String key)throws Exception{
        profile(key);JSONArray old=localProfiles(),rows=new JSONArray();
        for(int i=0;i<old.length();i++)if(!key.equals(old.getJSONObject(i).optString("key")))rows.put(old.get(i));
        write("local",obj("profiles",rows));return rows;
    }
}
