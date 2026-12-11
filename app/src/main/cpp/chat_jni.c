#include <jni.h>
#include <stdlib.h>
#include <stdint.h>
#include <stddef.h>
extern int tf_vk_chat_generate_messages(const char*,const uint8_t*,size_t,void(*)(void*,const uint8_t*,size_t),void*);
extern void tf_vk_chat_stop(void);
extern int tf_chat_generate_messages(const char*,const uint8_t*,size_t,void(*)(void*,const uint8_t*,size_t),void*);
extern void tf_chat_stop(void);
typedef struct {JNIEnv *env; jobject stream; jmethodID method;} Callback;
static void output(void *opaque,const uint8_t *bytes,size_t n){Callback*c=opaque;JNIEnv*e=c->env;if((*e)->ExceptionCheck(e))return;jbyteArray a=(*e)->NewByteArray(e,(jsize)n);if(!a)return;(*e)->SetByteArrayRegion(e,a,0,(jsize)n,(const jbyte*)bytes);(*e)->CallVoidMethod(e,c->stream,c->method,a);(*e)->DeleteLocalRef(e,a);}
JNIEXPORT void JNICALL Java_com_thinkoff_tensorfold_EngineBridge_generateNative(JNIEnv*e,jclass cls,jstring model,jbyteArray prompt,jobject stream){(void)cls;const char*m=(*e)->GetStringUTFChars(e,model,0);if(!m)return;jbyte*p=(*e)->GetByteArrayElements(e,prompt,0);if(!p){(*e)->ReleaseStringUTFChars(e,model,m);return;}jclass sc=(*e)->GetObjectClass(e,stream);jmethodID method=(*e)->GetMethodID(e,sc,"token","([B)V");if(!method)goto done;Callback c={e,stream,method};size_t plen=(size_t)(*e)->GetArrayLength(e,prompt);int code=-2;const char*dis=getenv("TF_DISABLE_VULKAN");if(!dis||dis[0]!='1'){setenv("TF_VK_CHAT_MAX_TOKENS","512",0);code=tf_vk_chat_generate_messages(m,(const uint8_t*)p,plen,output,&c);}if(code==-2){setenv("TF_CPU_EXPERT_POOL_BYTES","67108864",1);setenv("TF_QWEN4_RESIDENT_Q8","1",1);setenv("TF_CPU_THREADS","6",1);code=tf_chat_generate_messages(m,(const uint8_t*)p,plen,output,&c);}if(code&&!(*e)->ExceptionCheck(e)){jclass err=(*e)->FindClass(e,"java/lang/IllegalStateException");(*e)->ThrowNew(e,err,"TensorFold generation failed; check model files and memory");}done:(*e)->DeleteLocalRef(e,sc);(*e)->ReleaseByteArrayElements(e,prompt,p,JNI_ABORT);(*e)->ReleaseStringUTFChars(e,model,m);}
JNIEXPORT void JNICALL Java_com_thinkoff_tensorfold_EngineBridge_stopNative(JNIEnv*e,jclass c){(void)e;(void)c;tf_vk_chat_stop();tf_chat_stop();}
JNIEXPORT void JNICALL Java_com_thinkoff_tensorfold_EngineBridge_resetNative(JNIEnv*e,jclass c){(void)e;(void)c;}
