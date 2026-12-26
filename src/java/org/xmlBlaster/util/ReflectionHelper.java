/*------------------------------------------------------------------------------
Name:      ReflectionHelper.java
Project:   xmlBlaster.org
Copyright: xmlBlaster.org, see xmlBlaster-LICENSE file
------------------------------------------------------------------------------*/
package org.xmlBlaster.util;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;

/**
 * Reflection helpers.
 */
public final class ReflectionHelper {

   private ReflectionHelper() {
   }

   /**
    * Replacement for the deprecated <code>clazz.newInstance()</code> with the same behavior:
    * <ul>
    *  <li>The access is checked for the caller, pass <code>MethodHandles.lookup()</code></li>
    *  <li>An exception thrown by the constructor is thrown unchanged,
    *      it is not wrapped into an InvocationTargetException</li>
    *  <li>A missing no-argument constructor throws an InstantiationException</li>
    * </ul>
    * @param caller <code>MethodHandles.lookup()</code> of the calling class
    * @param clazz The class to instantiate with its no-argument constructor
    * @return The new instance
    */
   public static Object newInstance(MethodHandles.Lookup caller, Class<?> clazz) throws Exception {
      MethodHandle constructor;
      try {
         constructor = caller.findConstructor(clazz, MethodType.methodType(void.class));
      }
      catch (NoSuchMethodException e) {
         InstantiationException ex = new InstantiationException(clazz.getName());
         ex.initCause(e);
         throw ex;
      }
      if (Modifier.isAbstract(clazz.getModifiers()))
         throw new InstantiationException(); // as Class.newInstance()
      try {
         return constructor.invoke();
      }
      catch (Exception | Error e) {
         throw e;
      }
      catch (Throwable e) {
         throw new InstantiationException(clazz.getName() + ": " + e.toString());
      }
   }
}
