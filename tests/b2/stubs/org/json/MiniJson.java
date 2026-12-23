package org.json;
import java.util.*;
class MiniJson {
 final String s;int p;MiniJson(String x){s=x;}
 void ws(){while(p<s.length()&&Character.isWhitespace(s.charAt(p)))p++;}
 Object value()throws JSONException{ws();if(p>=s.length())throw new JSONException("EOF");char c=s.charAt(p);
 if(c=='"')return string();
 if(c=='['){p++;List<Object>a=new ArrayList<>();ws();if(p<s.length()&&s.charAt(p)==']'){p++;return a;}for(;;){a.add(value());ws();if(p>=s.length())throw new JSONException("array EOF");char d=s.charAt(p++);if(d==']')return a;if(d!=',')throw new JSONException("comma");}}
 if(c=='{'){p++;Map<String,Object>m=new LinkedHashMap<>();ws();if(p<s.length()&&s.charAt(p)=='}'){p++;return m;}for(;;){ws();String k=string();ws();if(p>=s.length()||s.charAt(p++)!=':')throw new JSONException("colon");m.put(k,value());ws();if(p>=s.length())throw new JSONException("object EOF");char d=s.charAt(p++);if(d=='}')return m;if(d!=',')throw new JSONException("comma");}}
 for(String k:new String[]{"true","false","null"})if(s.startsWith(k,p)){p+=k.length();return k.equals("null")?null:Boolean.valueOf(k);}
 int b=p;while(p<s.length()&&"-0123456789".indexOf(s.charAt(p))>=0)p++;try{return Long.valueOf(s.substring(b,p));}catch(Exception e){throw new JSONException("value");}}
 String string()throws JSONException{if(p>=s.length()||s.charAt(p++)!='"')throw new JSONException("quote");StringBuilder b=new StringBuilder();while(p<s.length()){char c=s.charAt(p++);if(c=='"')return b.toString();if(c=='\\'){if(p>=s.length())throw new JSONException("escape");c=s.charAt(p++);if(c=='n')c='\n';else if(c=='r')c='\r';else if(c=='t')c='\t';else if(c=='u'){c=(char)Integer.parseInt(s.substring(p,p+4),16);p+=4;}}b.append(c);}throw new JSONException("string EOF");}
 static String encode(Object o){if(o==null)return"null";if(o instanceof JSONObject)return o.toString();if(o instanceof String){String s=(String)o;return"\""+s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r").replace("\t","\\t")+"\"";}if(o instanceof Map){StringJoiner j=new StringJoiner(",","{","}");for(Object x:((Map<?,?>)o).entrySet()){Map.Entry<?,?>e=(Map.Entry<?,?>)x;j.add(encode(e.getKey())+":"+encode(e.getValue()));}return j.toString();}if(o instanceof List){StringJoiner j=new StringJoiner(",","[","]");for(Object x:(List<?>)o)j.add(encode(x));return j.toString();}return String.valueOf(o);}
}
