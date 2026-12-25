/*------------------------------------------------------------------------------
Name:      Container.java
Project:   xmlBlaster.org
Copyright: xmlBlaster.org, see xmlBlaster-LICENSE file
------------------------------------------------------------------------------*/
package org.xmlBlaster.util;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;

/**
 * Helper holding the callback interface an some user data to be 
 * looped through.
 */
final class Container {
   private final boolean useWeakReference;
   private Object callback;
   private Object userData;
   final long creation;
   
   /**
    * Weak reference on the callback which remembers its timeout key.
    * Once the callback is garbage collected it is put into the queue
    * so that the timer can remove the stale map entry.
    */
   static final class KeyedWeakReference extends WeakReference<I_Timeout> {
      final Timestamp key;
      KeyedWeakReference(I_Timeout callback, Timestamp key, ReferenceQueue<I_Timeout> queue) {
         super(callback, queue);
         this.key = key;
      }
   }

   /** @param callback The handle to callback a client (is checked already to be not null) */
   Container(boolean useWeakReference, I_Timeout callback, Object userData) {
      this(useWeakReference, callback, userData, null, null);
   }

   /**
    * @param callback The handle to callback a client (is checked already to be not null)
    * @param key The timeout key of this container, only used together with queue
    * @param queue If not null and useWeakReference: the garbage collected callback is reported to this queue
    */
   Container(boolean useWeakReference, I_Timeout callback, Object userData, Timestamp key, ReferenceQueue<I_Timeout> queue) {
      this.useWeakReference = useWeakReference;
      if (this.useWeakReference) {
         this.callback = (queue != null) ? new KeyedWeakReference(callback, key, queue) : new WeakReference(callback);
         if (userData != null) 
            this.userData = new WeakReference(userData);
      }
      else {
         this.callback = callback;
         this.userData = userData;
      }
      this.creation = System.currentTimeMillis();
   }

   /** @return The callback handle can be null for weak references */
   I_Timeout getCallback() {
      if (this.useWeakReference) {
         WeakReference weak = (WeakReference)this.callback;
         return (I_Timeout)weak.get();
      }
      else {
         return (I_Timeout)this.callback;
      }
   }
   /** @return The userData, can be null for weak references */
   Object getUserData() {
      if (this.userData == null) {
         return null;
      }
      if (this.useWeakReference) {
         WeakReference weak = (WeakReference)this.userData;
         return weak.get();
      }
      else {
         return this.userData;
      }
   }

   /** @return true if the given reference is the weak callback reference of this container */
   boolean holds(Object reference) {
      return this.callback == reference;
   }

   void reset() {
      if (this.callback != null && useWeakReference) {
         ((WeakReference)this.callback).clear();
      }
      this.callback = null;

      if (this.userData != null && useWeakReference) {
         ((WeakReference)this.userData).clear();
      }
      this.userData = null;
   }
   
   public String toString() {
      return "callback=" + (callback==null?"null":callback.toString()) + " userData=" + userData;
   }
}


