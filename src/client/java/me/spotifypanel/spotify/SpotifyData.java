package me.spotifypanel.spotify;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import me.spotifypanel.spotify.SpotifyClient.Item;
final class SpotifyData {
 private static final int RAW_SIZE=256;private SpotifyData(){}
 static String encodeQuery(String value){return URLEncoder.encode(value==null?"":value,StandardCharsets.UTF_8);}
 static String isrcOf(JsonObject item){if(item==null||!item.has("external_ids")||!item.get("external_ids").isJsonObject())return "";return str(item.getAsJsonObject("external_ids"),"isrc").trim();}
 static String artistsOf(JsonObject item){StringBuilder a=new StringBuilder();if(item.has("artists")&&item.get("artists").isJsonArray()){for(JsonElement e:item.getAsJsonArray("artists")){if(!e.isJsonObject())continue;if(a.length()>0)a.append(", ");a.append(str(e.getAsJsonObject(),"name"));}}else if(item.has("show")&&item.get("show").isJsonObject())a.append(str(item.getAsJsonObject("show"),"name"));return a.toString();}
 static String bestImage(JsonObject holder){if(!holder.has("images")||!holder.get("images").isJsonArray())return "";String best="",fallback="";long bw=Long.MAX_VALUE,fw=-1;for(JsonElement e:holder.getAsJsonArray("images")){if(!e.isJsonObject())continue;JsonObject im=e.getAsJsonObject();String url=str(im,"url");if(url.isEmpty())continue;long w=im.has("width")&&!im.get("width").isJsonNull()?lng(im,"width"):640;if(w>=RAW_SIZE&&w<bw){bw=w;best=url;}if(w>fw){fw=w;fallback=url;}}return best.isEmpty()?fallback:best;}
 static String str(JsonObject o,String k){JsonElement e=o.get(k);return e==null||e.isJsonNull()?"":e.getAsString();}
 static long lng(JsonObject o,String k){JsonElement e=o.get(k);return e==null||e.isJsonNull()?0:e.getAsLong();}
 static boolean bool(JsonObject o,String k){JsonElement e=o.get(k);return e!=null&&!e.isJsonNull()&&e.getAsBoolean();}
 static Item parseTrackItem(JsonObject item){String uri=str(item,"uri");if(uri.isEmpty())return null;String albumUri="";if(item.has("album")&&item.get("album").isJsonObject()){JsonObject a=item.getAsJsonObject("album");albumUri=str(a,"uri");if(albumUri.isEmpty()){String id=str(a,"id");if(!id.isEmpty())albumUri="spotify:album:"+id;}}String cover="",albumName="";if(item.has("album")&&item.get("album").isJsonObject()){JsonObject a=item.getAsJsonObject("album");cover=bestImage(a);albumName=str(a,"name");}String artistUri="",artistName="";if(item.has("artists")&&item.get("artists").isJsonArray()&&!item.getAsJsonArray("artists").isEmpty()&&item.getAsJsonArray("artists").get(0).isJsonObject()){JsonObject artist=item.getAsJsonArray("artists").get(0).getAsJsonObject();artistUri=str(artist,"uri");if(artistUri.isEmpty()){String id=str(artist,"id");if(!id.isEmpty())artistUri="spotify:artist:"+id;}artistName=str(artist,"name");}return new Item(str(item,"name"),artistsOf(item),lng(item,"duration_ms"),uri,albumUri,cover,albumName,isrcOf(item),artistUri,artistName);}
 static String errText(Throwable e){return e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();}
}
