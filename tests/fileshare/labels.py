"""Compile production toggle and labels against framework stubs, no sockets or Android UI."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
from shutil import copytree,copy2
base=Path('app/src/main/java/com/aion/assistant')
s=(base/'ui/MainActivity.java').read_text()
toggle=s.split('private final Toggle fileShareToggle = new SyncToggle() {')[1].split('    };')[0].replace('@Override ','')
overview=s.split('private void swApplyStatus(')[1].split('boolean on = ')[1].split('status.setText(text);')[0]
quick=s.split('final Feature f = swFeature(sys, "文件管理");')[1].split('(state, busy) -> {')[1].split('});')[0]
inline=s.split('String state = FileShareService.getRuntimeState();')[1].split('if (!android.text.TextUtils.equals')[0]
code='''import android.content.*;import com.aion.assistant.fileshare.*;
public class LabelTest extends Context {
 enum ToggleState {ON,OFF,UNKNOWN}
 boolean reject=true; String value; void setText(String s){value=s;}
 public Object startForegroundService(Intent i){if(reject) throw new SecurityException();return i;}
 public Object startService(Intent i){return reject?null:i;}
 Context getApplicationContext(){return this;}
 '''+toggle+'''
 String overview(ToggleState state){String title="文件管理"; boolean on = '''+overview+'''return text;}
 String quick(ToggleState state,boolean busy){ LabelTest val=this;'''+quick+'''return value;}
 String detail(){Context ctx=this; String state=FileShareService.getRuntimeState();'''+inline+'''return label;}
 public static void main(String[] args){LabelTest a=new LabelTest();
 for(int api:new int[]{27,24}){android.os.Build.VERSION.SDK_INT=api;
 for(boolean reject:new boolean[]{true,false}){
 a.reject=reject;
 if(!a.setSync(false).equals("已请求停止文件管理")||a.readSync()||!a.detail().contains("未启用"))throw new AssertionError();
 for(ToggleState st:new ToggleState[]{ToggleState.OFF,ToggleState.UNKNOWN}){
 String want=st==ToggleState.OFF?"开关已关闭":"无法读取";
 if(!want.equals(a.overview(st))||!want.equals(a.quick(st,false))||!"处理中…".equals(a.quick(st,true)))throw new AssertionError();}
 String msg=a.setSync(true);
 ToggleState state=a.readSync()?ToggleState.ON:ToggleState.OFF;
 String r=FileShareService.getRuntimeState(),o=a.overview(state),q=a.quick(state,false),d=a.detail();
 System.out.println(api+" "+state+" "+r+" / "+msg+" / "+o+" / "+q+" / "+d);
 if(!r.equals(reject?"FAILED":"STARTING")||!d.contains(reject?"启动失败":"尚未确认监听")||!o.equals(reject?"启动失败":"开关已打开")||!q.equals(o)||!msg.startsWith("已请求启动"))throw new AssertionError();
 }}}}
'''
with TemporaryDirectory() as t:
 d=Path(t)/'src';copytree('tests/fileshare/src',d);copy2(base/'fileshare/FileShareService.java',d/'com/aion/assistant/fileshare')
 (d/'LabelTest.java').write_text(code)
 run(['javac','--release','8','-encoding','UTF-8','-d',t,*d.rglob('*.java')],check=True)
 run(['java','-cp',t,'LabelTest'],check=True)
