package me.spotifypanel;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import me.spotifypanel.SpotifyClient.Item;

/** Shared parsing helpers for Spotify JSON payloads. */
final class SpotifyData {
 private static final int RAW_SIZE=256;
 private SpotifyData(){}
 static String encodeQuery(String value){return URLEncoder.encode(value==null?"":value,StandardCharsets.UTF_8);}
 static String isrcOf(JsonObject item){
  if(item==null||!item.has("external_ids")||!item.get("external_ids").isJsonObject())return "";
  return str(item.getAsJsonObject("external_ids"),"isrc").trim();
 }
 static String artistsOf(JsonObject item){
  StringBuilder artists=new StringBuilder();
  if(item.has("artists")&&item.get("artists").isJsonArray()){
   for(JsonElement artist:item.getAsJsonArray("artists")){
    if(!artist.isJsonObject())continue;if(artists.length()>0)artists.append(", ");artists.append(str(artist.getAsJsonObject(),"name"));
   }
  }else if(item.has("show")&&item.get("show").isJsonObject())artists.append(str(item.getAsJsonObject("show"),"name"));
  return artists.toString();
 }
 static String bestImage(JsonObject holder){
  if(!holder.has("images")||!holder.get("images").isJsonArray())return "";
  String best="",fallback="";long bestWidth=Long.MAX_VALUE,fallbackWidth=-1;
  for(JsonElement el:holder.getAsJsonArray("images")){
   if(!el.isJsonObject())continue;JsonObject image=el.getAsJsonObject();String url=str(image,"url");if(url.isEmpty())continue;
   long width=image.has("width")&&!image.get("width").isJsonNull()?lng(image,"width"):640;
   if(width>=RAW_SIZE&&width<bestWidth){bestWidth=width;best=url;}if(width>fallbackWidth){fallbackWidth=width;fallback=url;}
  }
  return best.isEmpty()?fallback:best;
 }
 static String str(JsonObject object,String key){JsonElement el=object.get(key);return el==null||el.isJsonNull()?"":el.getAsString();}
 static long lng(JsonObject object,String key){JsonElement el=object.get(key);return el==null||el.isJsonNull()?0:el.getAsLong();}
 static boolean bool(JsonObject object,String key){JsonElement el=object.get(key);return el!=null&&!el.isJsonNull()&&el.getAsBoolean();}
 static Item parseTrackItem(JsonObject item){
  String uri=str(item,"uri");if(uri.isEmpty())return null;String albumUri="";
  if(item.has("album")&&item.get("album").isJsonObject()){
   JsonObject album=item.getAsJsonObject("album");albumUri=str(album,"uri");
   if(albumUri.isEmpty()){String id=str(album,"id");if(!id.isEmpty())albumUri="spotify:album:"+id;}
  }
  String cover="",albumName="";
  if(item.has("album")&&item.get("album").isJsonObject()){JsonObject album=item.getAsJsonObject("album");cover=bestImage(album);albumName=str(album,"name");}
  return new Item(str(item,"name"),artistsOf(item),lng(item,"duration_ms"),uri,albumUri,cover,albumName,isrcOf(item));
 }
 static String errText(Throwable error){return error.getMessage()==null?error.getClass().getSimpleName():error.getMessage();}
}
